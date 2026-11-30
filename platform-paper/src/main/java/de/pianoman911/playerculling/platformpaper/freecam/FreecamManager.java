package de.pianoman911.playerculling.platformpaper.freecam;

import de.pianoman911.playerculling.core.culling.BaseFinderCuller;
import de.pianoman911.playerculling.core.culling.CullPlayer;
import de.pianoman911.playerculling.core.freecam.FreecamView;
import de.pianoman911.playerculling.platformcommon.config.PlayerCullingConfig;
import de.pianoman911.playerculling.platformpaper.PlayerCullingPlugin;
import de.pianoman911.playerculling.platformpaper.util.PaperNmsAdapter;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerChangedWorldEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.event.player.PlayerRespawnEvent;
import org.bukkit.event.player.PlayerTeleportEvent;
import org.bukkit.scheduler.BukkitTask;
import org.bukkit.util.BoundingBox;
import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;

import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Main thread half of the Anti-FreeCam / Base Finder protection.
 * <p>
 * What a player may see (the reveal) and whether the protection is on is NOT decided here anymore: that is
 * {@link BaseFinderCuller}, which runs on the multithreaded cull containers with the occlusion raycaster, and
 * publishes the {@link FreecamView} which the packet rewriter ({@link FreecamAccess}) reads.
 * Terrain Protection (is the player sealed in a cave, how high is the fake surface) is not decided here either:
 * {@link BaseFinderCuller} does it from the occlusion cache, see {@code TerrainTracker} / {@code TerrainSeal}.
 * What stays on the main thread because it needs the Bukkit API:
 * <ul>
 *   <li>tracking joins, teleports, respawns and world changes: publishes the fail-closed bootstrap view
 *   (which already assumes "sealed" below {@code ceiling-y})</li>
 *   <li>sending the chunks again which the cull thread asked for (rate limited)</li>
 *   <li>hiding entities inside the hidden range and above the fake surface (F3 entity counter, entity spawns)</li>
 * </ul>
 */
@NullMarked
public final class FreecamManager implements Listener, FreecamAccess {

    private static final int TICK_PERIOD = 10;
    private static final int DRAIN_PERIOD = 2;
    private static final int MAX_RESEND_PER_DRAIN = 24;

    private final PlayerCullingPlugin plugin;
    private final PaperNmsAdapter adapter;
    private final PlayerCullingConfig.Freecam config;
    private final Map<UUID, State> states = new ConcurrentHashMap<>();
    private @Nullable BukkitTask task;
    private @Nullable BukkitTask drainTask;

    private static final class State {
        boolean bootstrapped;
        int entityTicks;
        boolean lastActive;
        int lastTerrainFloor = FreecamView.NO_TERRAIN;
        /** Chunks the cull thread wants sent again (added from the cull threads, drained on the main thread). */
        final Set<Long> resendQueue = ConcurrentHashMap.newKeySet();
        volatile boolean resendSurroundings;
        final Map<Long, Integer> lastResend = new HashMap<>();
        final Set<UUID> hiddenEntities = new HashSet<>();
    }

    public FreecamManager(PlayerCullingPlugin plugin, PaperNmsAdapter adapter, PlayerCullingConfig.Freecam config) {
        this.plugin = plugin;
        this.adapter = adapter;
        this.config = config;
    }

    public boolean enable() {
        if (!this.adapter.enableFreecam(this)) {
            return false;
        }
        this.plugin.getPlatform().setFreecam(this);
        Bukkit.getPluginManager().registerEvents(this, this.plugin);
        for (Player player : Bukkit.getOnlinePlayers()) {
            this.track(player, player.getLocation(), false);
        }
        // from here on the cull threads run the Base Finder pass (every tracked player already has a bootstrap view)
        this.plugin.getCullShip().setBaseFinderAvailable(true);
        this.task = Bukkit.getScheduler().runTaskTimer(this.plugin, this::tick, TICK_PERIOD, TICK_PERIOD);
        this.drainTask = Bukkit.getScheduler().runTaskTimer(this.plugin, this::drainAll, DRAIN_PERIOD, DRAIN_PERIOD);
        return true;
    }

    public void shutdown() {
        this.plugin.getCullShip().setBaseFinderAvailable(false);
        if (this.task != null) {
            this.task.cancel();
        }
        if (this.drainTask != null) {
            this.drainTask.cancel();
        }
        org.bukkit.event.HandlerList.unregisterAll(this);
        for (Map.Entry<UUID, State> entry : this.states.entrySet()) {
            CullPlayer cullPlayer = this.plugin.getCullShip().getPlayer(entry.getKey());
            if (cullPlayer != null) {
                cullPlayer.getBaseFinder().release();
            }
        }
        this.adapter.disableFreecam();
        this.plugin.getPlatform().setFreecam(null);
        for (Map.Entry<UUID, State> entry : this.states.entrySet()) {
            Player player = Bukkit.getPlayer(entry.getKey());
            if (player == null) continue;
            this.showAll(player, entry.getValue());
            this.resendAround(player);
        }
        this.states.clear();
    }

    @Override
    public PlayerCullingConfig.Freecam config() {
        return this.config;
    }

    @Override
    public @Nullable FreecamView view(UUID player) {
        CullPlayer cullPlayer = this.plugin.getCullShip().getPlayer(player);
        return cullPlayer == null ? null : cullPlayer.getBaseFinder().view();
    }

    private boolean enabledIn(World world) {
        return this.config.worlds.contains(world.getName());
    }

    // ── asked for by the cull threads (Base Finder pass) ─────────────────

    /** Any thread: these chunks have to be sent to the player again, drained on the main thread. */
    public void queueChunks(UUID player, long[] chunkKeys) {
        State state = this.states.get(player);
        if (state == null) return;
        for (long key : chunkKeys) {
            state.resendQueue.add(key);
        }
    }

    /** Any thread: all chunks around the player have to be sent again (protection on/off, terrain floor). */
    public void queueSurroundings(UUID player) {
        State state = this.states.get(player);
        if (state != null) {
            state.resendSurroundings = true;
        }
    }

    // ── events ───────────────────────────────────────────────────────────

    @EventHandler
    public void onJoin(PlayerJoinEvent event) {
        this.track(event.getPlayer(), event.getPlayer().getLocation(), false);
    }

    @EventHandler
    public void onQuit(PlayerQuitEvent event) {
        this.states.remove(event.getPlayer().getUniqueId());
    }

    @EventHandler
    public void onTeleport(PlayerTeleportEvent event) {
        Location to = event.getTo();
        if (to.getWorld() != null) {
            to.getWorld().getChunkAtAsync(to); // start loading, never block the main thread
        }
        this.track(event.getPlayer(), to, true);
    }

    @EventHandler
    public void onRespawn(PlayerRespawnEvent event) {
        Location to = event.getRespawnLocation();
        if (to.getWorld() != null) {
            to.getWorld().getChunkAtAsync(to);
        }
        this.track(event.getPlayer(), to, true);
    }

    @EventHandler
    public void onWorldChange(PlayerChangedWorldEvent event) {
        this.track(event.getPlayer(), event.getPlayer().getLocation(), false);
    }

    private void dropState(Player player) {
        State state = this.states.remove(player.getUniqueId());
        if (state != null) {
            this.showAll(player, state);
            // the cull thread drops the view of a player outside the protected worlds by itself
        }
    }

    /**
     * (Re)initialises the player for a location and publishes the fail-closed bootstrap view (masking range and,
     * below {@code ceiling-y}, the fake surface), which is in place before the chunks of the location are sent.
     * The cull thread replaces it with the real result of the occlusion pass (reveal, activation, sealed check).
     *
     * @param waitForTarget teleports: the live position of the player is still the old one
     */
    private void track(Player player, Location at, boolean waitForTarget) {
        World world = at.getWorld();
        if (world == null || !this.enabledIn(world)) {
            this.dropState(player);
            return;
        }
        State state = this.states.computeIfAbsent(player.getUniqueId(), id -> new State());
        state.lastTerrainFloor = FreecamView.NO_TERRAIN;
        this.bootstrap(player, state, at, waitForTarget);
    }

    private void bootstrap(Player player, State state, Location at, boolean waitForTarget) {
        CullPlayer cullPlayer = this.plugin.getCullShip().getPlayer(player.getUniqueId());
        World world = at.getWorld();
        if (cullPlayer == null || world == null) {
            state.bootstrapped = false; // no CullPlayer yet, the tick tries again
            return;
        }
        cullPlayer.getBaseFinder().bootstrap(this.plugin.getPlatform().provideWorld(world), at.getX(), at.getY(),
                at.getZ(), waitForTarget);
        state.bootstrapped = true;
    }

    // ── tick ─────────────────────────────────────────────────────────────

    private void tick() {
        for (Map.Entry<UUID, State> entry : this.states.entrySet()) {
            Player player = Bukkit.getPlayer(entry.getKey());
            if (player == null || !player.isOnline()) continue;
            if (!this.enabledIn(player.getWorld())) {
                this.dropState(player);
                continue;
            }
            State state = entry.getValue();
            try {
                if (!state.bootstrapped) {
                    this.bootstrap(player, state, player.getLocation(), false);
                }
                this.entityScan(player, state);
            } catch (Throwable throwable) {
                this.plugin.getSLF4JLogger().warn("Freecam update failed for {}", player.getName(), throwable);
            }
        }
    }

    private void drainAll() {
        for (Map.Entry<UUID, State> entry : this.states.entrySet()) {
            State state = entry.getValue();
            if (state.resendQueue.isEmpty() && !state.resendSurroundings) continue;
            Player player = Bukkit.getPlayer(entry.getKey());
            if (player == null || !player.isOnline()) continue;
            try {
                this.drainResends(player, state);
            } catch (Throwable throwable) {
                this.plugin.getSLF4JLogger().warn("Freecam chunk resend failed for {}", player.getName(), throwable);
            }
        }
    }

    private void entityScan(Player player, State state) {
        if (!this.config.pieChartProtection) return;
        CullPlayer cullPlayer = this.plugin.getCullShip().getPlayer(player.getUniqueId());
        FreecamView view = cullPlayer == null ? null : cullPlayer.getBaseFinder().view();
        if (view == null) return;
        if (++state.entityTicks >= 4 || view.active != state.lastActive
                || view.terrainFloorY != state.lastTerrainFloor) {
            state.entityTicks = 0;
            state.lastActive = view.active;
            state.lastTerrainFloor = view.terrainFloorY;
            this.updateEntities(player, state, view);
        }
    }

    // ── resending chunks ─────────────────────────────────────────────────

    private void drainResends(Player player, State state) {
        World world = player.getWorld();
        int now = Bukkit.getCurrentTick();
        if (state.resendSurroundings) {
            state.resendSurroundings = false;
            int r = Math.min(player.getSendViewDistance(), 12);
            int pcx = player.getLocation().getBlockX() >> 4, pcz = player.getLocation().getBlockZ() >> 4;
            for (int dx = -r; dx <= r; dx++)
                for (int dz = -r; dz <= r; dz++)
                    state.resendQueue.add(chunkKey(pcx + dx, pcz + dz));
        }
        int sent = 0;
        Set<Long> deferred = null; // only allocated when something has to wait
        var it = state.resendQueue.iterator();
        while (it.hasNext() && sent < MAX_RESEND_PER_DRAIN) {
            long key = it.next();
            it.remove();
            int cx = (int) (key >> 32), cz = (int) key;
            Integer last = state.lastResend.get(key);
            if (last != null && now - last < 10) {
                // try again later: the same chunk is sent at most every 10 ticks
                if (deferred == null) deferred = new HashSet<>();
                deferred.add(key);
                continue;
            }
            if (world.isChunkLoaded(cx, cz)) {
                state.lastResend.put(key, now);
                this.adapter.resendChunk(player, cx, cz);
                sent++;
            }
        }
        if (deferred != null) state.resendQueue.addAll(deferred);
        if (state.lastResend.size() > 4096) state.lastResend.clear();
    }

    private void resendAround(Player player) {
        int r = Math.min(player.getSendViewDistance(), 12);
        int pcx = player.getLocation().getBlockX() >> 4, pcz = player.getLocation().getBlockZ() >> 4;
        for (int dx = -r; dx <= r; dx++)
            for (int dz = -r; dz <= r; dz++)
                if (player.getWorld().isChunkLoaded(pcx + dx, pcz + dz)) this.adapter.resendChunk(player, pcx + dx, pcz + dz);
    }

    private static long chunkKey(int x, int z) {
        return ((long) x << 32) | (z & 0xFFFFFFFFL);
    }

    // ── entities (F3 entity counter / pie chart) ─────────────────────────

    private void updateEntities(Player player, State state, FreecamView view) {
        boolean fake = view.terrainFloorY != FreecamView.NO_TERRAIN;
        if (!view.active && !fake && state.hiddenEntities.isEmpty()) {
            return; // nothing hidden and nothing to hide: the scan below could only find an empty result
        }
        PlayerCullingConfig.Freecam c = this.config;
        int r = Math.min(player.getSendViewDistance(), 10) * 16;
        // the box reaches up to the world top while the terrain is faked: villages, outposts and everything else
        // above the fake surface must not be announced by entity spawns either
        double top = fake ? player.getWorld().getMaxHeight() : c.ceilingY;
        BoundingBox box = new BoundingBox(view.px - r, player.getWorld().getMinHeight(), view.pz - r,
                view.px + r, top, view.pz + r);
        Collection<Entity> inRange = view.active || fake ? player.getWorld().getNearbyEntities(box) : java.util.List.of();
        Set<UUID> shouldHide = new HashSet<>();
        Location scratch = new Location(null, 0, 0, 0); // reused, getLocation(scratch) does not allocate
        for (Entity entity : inRange) {
            if (entity instanceof Player) continue; // players are handled by the culling itself
            Location l = entity.getLocation(scratch);
            int ey = l.getBlockY();
            boolean aboveFake = fake && ey > view.terrainFloorY;
            // above the fake surface nothing is revealed, below it the normal reveal decides (only while active)
            if (!aboveFake && (!view.active || ey > c.ceilingY || view.isRevealed(l.getBlockX(), ey, l.getBlockZ()))) {
                continue;
            }
            shouldHide.add(entity.getUniqueId());
            if (state.hiddenEntities.add(entity.getUniqueId())) {
                player.hideEntity(this.plugin, entity);
            }
        }
        var it = state.hiddenEntities.iterator();
        while (it.hasNext()) {
            UUID id = it.next();
            if (shouldHide.contains(id)) continue;
            it.remove();
            Entity entity = Bukkit.getEntity(id);
            if (entity != null) player.showEntity(this.plugin, entity);
        }
    }

    private void showAll(Player player, State state) {
        for (UUID id : state.hiddenEntities) {
            Entity entity = Bukkit.getEntity(id);
            if (entity != null) player.showEntity(this.plugin, entity);
        }
        state.hiddenEntities.clear();
    }
}
