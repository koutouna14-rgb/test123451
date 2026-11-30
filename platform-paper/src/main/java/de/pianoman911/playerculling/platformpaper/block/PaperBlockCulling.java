package de.pianoman911.playerculling.platformpaper.block;

import de.pianoman911.playerculling.core.culling.CullPlayer;
import de.pianoman911.playerculling.platformcommon.util.BlockPosLong;
import de.pianoman911.playerculling.platformcommon.config.PlayerCullingConfig;
import de.pianoman911.playerculling.platformpaper.PlayerCullingPlugin;
import de.pianoman911.playerculling.platformpaper.platform.PaperPlatform;
import de.pianoman911.playerculling.platformpaper.platform.PaperWorld;
import de.pianoman911.playerculling.platformpaper.util.ChunkCamouflageHandler;
import io.papermc.paper.event.packet.PlayerChunkLoadEvent;
import io.papermc.paper.event.packet.PlayerChunkUnloadEvent;
import org.bukkit.Bukkit;
import org.bukkit.Chunk;
import org.bukkit.ChunkSnapshot;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.Tag;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.block.BlockFace;
import org.bukkit.block.BlockState;
import org.bukkit.block.TileState;
import org.bukkit.block.data.BlockData;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.BlockBreakEvent;
import org.bukkit.event.block.BlockBurnEvent;
import org.bukkit.event.block.BlockExplodeEvent;
import org.bukkit.event.block.BlockMultiPlaceEvent;
import org.bukkit.event.block.BlockPistonExtendEvent;
import org.bukkit.event.block.BlockPistonRetractEvent;
import org.bukkit.event.block.BlockPlaceEvent;
import org.bukkit.event.entity.EntityChangeBlockEvent;
import org.bukkit.event.entity.EntityExplodeEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.event.world.ChunkLoadEvent;
import org.bukkit.event.world.ChunkUnloadEvent;
import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Block ESP protection: keeps an index of the configured blocks (chests, crafting tables, ...) of every loaded chunk
 * and hides them from players who can't see them, by sending air for those positions. As soon as the block becomes
 * visible again, the real block (including block entity data) is sent again.
 * <p>
 * Not supported on Folia, as it relies on the global scheduler and on accessing blocks around the player.
 */
@NullMarked
public final class PaperBlockCulling implements Listener, ChunkCamouflageHandler {

    private final PlayerCullingPlugin plugin;
    private final PaperPlatform platform;
    private final Set<Material> targets;
    private final BlockData air = Material.AIR.createBlockData();
    private volatile boolean shutdown = false;
    // chunk packet camouflage: blocks camouflaged in a chunk packet, waiting for the PlayerChunkLoadEvent of it
    private final Map<UUID, Map<Long, long[]>> packetHidden = new ConcurrentHashMap<>();
    private boolean chunkCamouflage = false;

    public PaperBlockCulling(PlayerCullingPlugin plugin, PaperPlatform platform, List<String> types) {
        this.plugin = plugin;
        this.platform = platform;
        this.targets = this.resolve(types);
        if (plugin.getCullShip().getConfig().getDelegate().culling.blocks.signs) {
            this.targets.addAll(Tag.ALL_SIGNS.getValues());
            this.targets.addAll(Tag.ALL_HANGING_SIGNS.getValues());
        }
    }

    private Set<Material> resolve(List<String> entries) {
        Set<Material> result = EnumSet.noneOf(Material.class);
        for (String raw : entries) {
            String entry = raw.trim();
            if (entry.isEmpty()) {
                continue;
            }
            if (entry.startsWith("#")) {
                NamespacedKey key = NamespacedKey.fromString(entry.substring(1));
                Tag<Material> tag = key == null ? null : Bukkit.getTag(Tag.REGISTRY_BLOCKS, key, Material.class);
                if (tag == null) {
                    this.plugin.getSLF4JLogger().warn("Unknown block tag in culling.blocks.types: {}", entry);
                    continue;
                }
                result.addAll(tag.getValues());
                continue;
            }
            Material material = Material.matchMaterial(entry);
            if (material == null || !material.isBlock()) {
                this.plugin.getSLF4JLogger().warn("Unknown block in culling.blocks.types: {}", entry);
                continue;
            }
            result.add(material);
        }
        return result;
    }

    public void enable() {
        if (this.targets.isEmpty()) {
            this.plugin.getSLF4JLogger().warn("Block culling is enabled, but no valid block types are configured");
            return;
        }
        Bukkit.getPluginManager().registerEvents(this, this.plugin);
        PlayerCullingConfig.Blocks config = this.plugin.getCullShip().getConfig().getDelegate().culling.blocks;
        if (config.chunkPacketCamouflage) {
            if (!config.camouflage) {
                this.plugin.getSLF4JLogger().warn("culling.blocks.chunk-packet-camouflage needs culling.blocks.camouflage, it stays disabled");
            } else {
                try {
                    this.chunkCamouflage = this.platform.getNmsAdapter().enableChunkCamouflage(this.targets, this);
                } catch (Throwable throwable) {
                    this.plugin.getSLF4JLogger().error("Failed to enable chunk packet camouflage", throwable);
                }
                if (this.chunkCamouflage) {
                    this.plugin.getSLF4JLogger().info("Chunk packet camouflage enabled");
                } else {
                    this.plugin.getSLF4JLogger().warn("Chunk packet camouflage is not available on this server, it stays disabled");
                }
            }
        }
        for (World world : Bukkit.getWorlds()) {
            for (Chunk chunk : world.getLoadedChunks()) {
                this.scanChunk(chunk);
            }
        }
        this.plugin.getSLF4JLogger().info("Block culling enabled for {} block types", this.targets.size());
    }

    /**
     * Stops hiding blocks and shows everything again, must be called on the main thread.
     */
    public void shutdown() {
        this.shutdown = true;
        if (this.chunkCamouflage) {
            this.chunkCamouflage = false;
            this.platform.getNmsAdapter().disableChunkCamouflage();
        }
        this.packetHidden.clear();
        for (CullPlayer cullPlayer : this.plugin.getCullShip().getPlayers()) {
            cullPlayer.resetHidden();
        }
    }

    public boolean isTarget(Material material) {
        return this.targets.contains(material);
    }

    // ---------------------------------------------------------------- hide / reveal

    public void apply(Player player, PaperWorld paperWorld, long[] hide, long[] reveal) {
        if (Bukkit.isPrimaryThread()) {
            this.apply0(player, paperWorld, hide, reveal);
        } else {
            Bukkit.getScheduler().runTask(this.plugin, () -> this.apply0(player, paperWorld, hide, reveal));
        }
    }

    private void apply0(Player player, PaperWorld paperWorld, long[] hide, long[] reveal) {
        World world = paperWorld.getWorld();
        if (!player.isConnected() || player.getWorld() != world) {
            return;
        }

        // 5. collect all changes per chunk and send one multi block change packet per chunk (section)
        Map<Long, Map<Location, BlockData>> changes = new HashMap<>();
        List<Block> tileBlocks = null;

        boolean camouflage = this.plugin.getCullShip().getConfig().getDelegate().culling.blocks.camouflage;
        if (!this.shutdown) {
            for (long packed : hide) {
                int x = BlockPosLong.x(packed);
                int y = BlockPosLong.y(packed);
                int z = BlockPosLong.z(packed);
                if (!world.isChunkLoaded(x >> 4, z >> 4)) {
                    continue;
                }
                Block block = world.getBlockAt(x, y, z);
                if (!this.targets.contains(block.getType())) {
                    // the index is outdated (block changed by a plugin, ...), forget it, the client got the update
                    paperWorld.removeCullableBlock(x, y, z);
                    continue;
                }
                changes.computeIfAbsent(BlockPosLong.chunkKeyOfBlock(x, z), key -> new HashMap<>())
                        .put(block.getLocation(), camouflage ? this.camouflageFor(block) : this.air);
            }
        }

        for (long packed : reveal) {
            int x = BlockPosLong.x(packed);
            int y = BlockPosLong.y(packed);
            int z = BlockPosLong.z(packed);
            if (!world.isChunkLoaded(x >> 4, z >> 4)) {
                continue;
            }
            Block block = world.getBlockAt(x, y, z);
            changes.computeIfAbsent(BlockPosLong.chunkKeyOfBlock(x, z), key -> new HashMap<>())
                    .put(block.getLocation(), block.getBlockData());
            if (block.getState(false) instanceof TileState) {
                if (tileBlocks == null) {
                    tileBlocks = new ArrayList<>();
                }
                tileBlocks.add(block);
            }
        }

        for (Map<Location, BlockData> chunkChanges : changes.values()) {
            if (chunkChanges.size() == 1) {
                Map.Entry<Location, BlockData> only = chunkChanges.entrySet().iterator().next();
                player.sendBlockChange(only.getKey(), only.getValue());
            } else {
                player.sendMultiBlockChange(chunkChanges);
            }
        }

        // block entity data (e.g. bed colors, chest data) has to follow the block change
        if (tileBlocks != null) {
            for (Block block : tileBlocks) {
                if (block.getState(false) instanceof TileState tileState) {
                    player.sendBlockUpdate(block.getLocation(), tileState);
                }
            }
        }
    }

    private static final BlockFace[] CAMOUFLAGE_FACES = {
            BlockFace.DOWN, BlockFace.UP, BlockFace.NORTH, BlockFace.SOUTH, BlockFace.EAST, BlockFace.WEST
    };

    /**
     * The block the client sees instead of a hidden block: the most common plain solid neighbour (ties: the one
     * below wins), so a chest buried in stone becomes stone and one in deepslate becomes deepslate.
     * Air if there is no such neighbour. Never loads chunks.
     */
    private BlockData camouflageFor(Block block) {
        World world = block.getWorld();
        BlockData[] datas = new BlockData[6];
        Material[] types = new Material[6];
        int[] counts = new int[6];
        int found = 0;
        for (BlockFace face : CAMOUFLAGE_FACES) {
            int nx = block.getX() + face.getModX();
            int ny = block.getY() + face.getModY();
            int nz = block.getZ() + face.getModZ();
            if (ny < world.getMinHeight() || ny >= world.getMaxHeight() || !world.isChunkLoaded(nx >> 4, nz >> 4)) {
                continue;
            }
            Block neighbour = world.getBlockAt(nx, ny, nz);
            Material type = neighbour.getType();
            if (!type.isSolid() || !type.isOccluding() || type.isInteractable() || type.hasGravity()
                    || type == Material.BEDROCK || this.targets.contains(type)) {
                continue;
            }
            int index = -1;
            for (int i = 0; i < found; i++) {
                if (types[i] == type) {
                    index = i;
                    break;
                }
            }
            if (index == -1) {
                index = found++;
                types[index] = type;
                datas[index] = neighbour.getBlockData();
            }
            counts[index]++;
        }
        int best = -1;
        for (int i = 0; i < found; i++) {
            if (best == -1 || counts[i] > counts[best]) {
                best = i;
            }
        }
        return best == -1 ? this.air : datas[best];
    }

    // ---------------------------------------------------------------- index maintenance

    private void scanChunk(Chunk chunk) {
        World world = chunk.getWorld();
        int chunkX = chunk.getX();
        int chunkZ = chunk.getZ();
        PaperWorld paperWorld = this.platform.provideWorld(world);
        ChunkSnapshot snapshot = chunk.getChunkSnapshot(true, false, false);
        int minY = world.getMinHeight();
        int maxY = world.getMaxHeight();

        this.plugin.getServer().getAsyncScheduler().runNow(this.plugin, task -> {
            int top = minY;
            for (int x = 0; x < 16; x++) {
                for (int z = 0; z < 16; z++) {
                    top = Math.max(top, snapshot.getHighestBlockYAt(x, z));
                }
            }
            top = Math.min(top, maxY - 1);

            long[] found = new long[16];
            int size = 0;
            int firstSection = 0;
            int lastSection = (top - minY) >> 4;
            for (int section = firstSection; section <= lastSection; section++) {
                if (snapshot.isSectionEmpty(section)) {
                    continue; // 6. only air in this 16x16x16 section
                }
                int fromY = Math.max(minY + (section << 4), minY);
                int toY = Math.min(minY + (section << 4) + 15, top);
                for (int y = fromY; y <= toY; y++) {
                    for (int x = 0; x < 16; x++) {
                        for (int z = 0; z < 16; z++) {
                            if (!this.targets.contains(snapshot.getBlockType(x, y, z))) {
                                continue;
                            }
                            if (size == found.length) {
                                found = Arrays.copyOf(found, size * 2);
                            }
                            found[size++] = BlockPosLong.pack((chunkX << 4) + x, y, (chunkZ << 4) + z);
                        }
                    }
                }
            }
            if (world.isChunkLoaded(chunkX, chunkZ)) { // might have been unloaded in the meantime
                paperWorld.setChunkCullableBlocks(chunkX, chunkZ, Arrays.copyOf(found, size));
            }
        });
    }

    private void track(@Nullable Block block) {
        if (block != null && this.targets.contains(block.getType())) {
            this.platform.provideWorld(block.getWorld()).addCullableBlock(block.getX(), block.getY(), block.getZ());
        }
    }

    private void untrack(Block block) {
        this.platform.provideWorld(block.getWorld()).removeCullableBlock(block.getX(), block.getY(), block.getZ());
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onChunkLoad(ChunkLoadEvent event) {
        this.scanChunk(event.getChunk());
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onChunkUnload(ChunkUnloadEvent event) {
        Chunk chunk = event.getChunk();
        this.platform.provideWorld(event.getWorld()).removeChunkCullableBlocks(chunk.getX(), chunk.getZ());
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onPlace(BlockPlaceEvent event) {
        if (event instanceof BlockMultiPlaceEvent multiPlace) { // beds
            for (BlockState state : multiPlace.getReplacedBlockStates()) {
                this.track(state.getBlock());
            }
        }
        this.track(event.getBlockPlaced());
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onBreak(BlockBreakEvent event) {
        this.untrack(event.getBlock());
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onBurn(BlockBurnEvent event) {
        this.untrack(event.getBlock());
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onExplode(BlockExplodeEvent event) {
        for (Block block : event.blockList()) {
            this.untrack(block);
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onExplode(EntityExplodeEvent event) {
        for (Block block : event.blockList()) {
            this.untrack(block);
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onEntityChangeBlock(EntityChangeBlockEvent event) { // falling anvils, endermen, ...
        this.untrack(event.getBlock());
        if (this.targets.contains(event.getTo())) {
            this.platform.provideWorld(event.getBlock().getWorld())
                    .addCullableBlock(event.getBlock().getX(), event.getBlock().getY(), event.getBlock().getZ());
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onPistonExtend(BlockPistonExtendEvent event) {
        this.handlePiston(event.getBlocks(), event.getDirection());
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onPistonRetract(BlockPistonRetractEvent event) {
        this.handlePiston(event.getBlocks(), event.getDirection());
    }

    private void handlePiston(List<Block> moved, BlockFace direction) {
        // Not sure about the direction semantic between versions, so check both sides after the move.
        // Only blocks which currently are a target get tracked, so extra candidates are harmless.
        List<Block> candidates = null;
        for (Block block : moved) {
            if (!this.targets.contains(block.getType())) {
                continue;
            }
            this.untrack(block);
            if (candidates == null) {
                candidates = new ArrayList<>();
            }
            candidates.add(block.getRelative(direction));
            candidates.add(block.getRelative(direction.getOppositeFace()));
        }
        if (candidates == null) {
            return;
        }
        List<Block> toCheck = candidates;
        Bukkit.getScheduler().runTaskLater(this.plugin, () -> {
            for (Block block : toCheck) {
                this.track(block);
            }
        }, 2L);
    }

    // ---------------------------------------------------------------- chunk packet camouflage

    @Override
    public boolean shouldCamouflage(UUID playerId, World world) {
        if (this.shutdown) {
            return false;
        }
        CullPlayer cullPlayer = this.plugin.getCullShip().getPlayer(playerId);
        // no CullPlayer yet (very first chunks of a joining player): send the real chunk, the normal pass hides it
        return cullPlayer != null && cullPlayer.allowsChunkCamouflage(this.platform.provideWorld(world));
    }

    @Override
    public int minHideDistance() {
        return this.plugin.getCullShip().getConfig().getDelegate().culling.blocks.minHideDistance;
    }

    @Override
    public void onChunkCamouflaged(UUID playerId, World world, int chunkX, int chunkZ, long[] packedPositions) {
        // make sure the blocks are in the index, otherwise they could never be revealed again
        PaperWorld paperWorld = this.platform.provideWorld(world);
        for (long packed : packedPositions) {
            paperWorld.addCullableBlock(BlockPosLong.x(packed), BlockPosLong.y(packed), BlockPosLong.z(packed));
        }
        this.packetHidden.computeIfAbsent(playerId, key -> new ConcurrentHashMap<>())
                .put(BlockPosLong.chunkKey(chunkX, chunkZ), packedPositions);
    }

    @EventHandler
    public void onQuit(PlayerQuitEvent event) {
        this.packetHidden.remove(event.getPlayer().getUniqueId());
    }

    // ---------------------------------------------------------------- client chunk state

    @EventHandler(priority = EventPriority.MONITOR)
    public void onPlayerChunkLoad(PlayerChunkLoadEvent event) {
        UUID playerId = event.getPlayer().getUniqueId();
        Chunk chunk = event.getChunk();
        CullPlayer cullPlayer = this.plugin.getCullShip().getPlayer(playerId);
        if (cullPlayer != null) {
            cullPlayer.forgetBlocksInChunk(chunk.getX(), chunk.getZ());
        }
        // after the forget: blocks which the chunk packet already camouflaged count as hidden
        Map<Long, long[]> perChunk = this.packetHidden.get(playerId);
        if (perChunk != null) {
            long[] camouflaged = perChunk.remove(BlockPosLong.chunkKey(chunk.getX(), chunk.getZ()));
            if (camouflaged != null && cullPlayer != null) {
                cullPlayer.markBlocksHiddenByPacket(this.platform.provideWorld(chunk.getWorld()),
                        chunk.getX(), chunk.getZ(), camouflaged);
            }
        }
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onPlayerChunkUnload(PlayerChunkUnloadEvent event) {
        UUID playerId = event.getPlayer().getUniqueId();
        Chunk chunk = event.getChunk();
        Map<Long, long[]> perChunk = this.packetHidden.get(playerId);
        if (perChunk != null) {
            perChunk.remove(BlockPosLong.chunkKey(chunk.getX(), chunk.getZ()));
        }
        CullPlayer cullPlayer = this.plugin.getCullShip().getPlayer(playerId);
        if (cullPlayer != null) {
            cullPlayer.forgetBlocksInChunk(chunk.getX(), chunk.getZ());
        }
    }
}
