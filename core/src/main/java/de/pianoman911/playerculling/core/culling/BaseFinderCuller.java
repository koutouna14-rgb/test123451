package de.pianoman911.playerculling.core.culling;

import de.pianoman911.playerculling.core.freecam.FreecamView;
import de.pianoman911.playerculling.core.freecam.OcclusionReveal;
import de.pianoman911.playerculling.core.freecam.PackedSet;
import de.pianoman911.playerculling.core.freecam.ProtectionState;
import de.pianoman911.playerculling.core.freecam.RevealDelta;
import de.pianoman911.playerculling.core.freecam.RevealField;
import de.pianoman911.playerculling.core.freecam.TerrainSeal;
import de.pianoman911.playerculling.core.freecam.TerrainTracker;
import de.pianoman911.playerculling.core.occlusion.OcclusionCullingInstance;
import de.pianoman911.playerculling.core.util.CameraMode;
import de.pianoman911.playerculling.core.util.ClientsideUtil;
import de.pianoman911.playerculling.platformcommon.cache.DataProvider;
import de.pianoman911.playerculling.platformcommon.config.PlayerCullingConfig;
import de.pianoman911.playerculling.platformcommon.platform.entity.PlatformPlayer;
import de.pianoman911.playerculling.platformcommon.platform.world.PlatformWorld;
import de.pianoman911.playerculling.platformcommon.vector.Vec3d;

import java.util.Set;
import java.util.UUID;

/**
 * Base Finder (Anti-FreeCam) for one player, driven by the multithreaded occlusion system of the player culling.
 * <p>
 * It runs inside {@link CullPlayer#cull()}, so on the {@link CullContainer} thread of the player, with the same
 * time budget and panic/transfer handling as player and block culling, the same voxel cache
 * ({@link DataProvider}) and the same faced occlusion raycaster ({@link OcclusionCullingInstance}).
 * Per pass it
 * <ol>
 *   <li>updates the on/off state ({@link ProtectionState}); the "is there an open path to the surface" check
 *   floods through open cells of the occlusion cache,</li>
 *   <li>decides Terrain Protection ({@link TerrainTracker}, {@link TerrainSeal}): is the player sealed in a cave
 *   (flood through the same occlusion cache) and how high is the faked surface above him,</li>
 *   <li>floods the cells the player can see ({@link OcclusionReveal}), first person plus both third person cameras,</li>
 *   <li>publishes the result as an immutable {@link FreecamView} for the network threads, and asks the platform
 *   to send the chunks again whose reveal or terrain floor changed.</li>
 * </ol>
 * Nothing in here touches the main thread or the Bukkit API. Fail closed: unknown chunk data is never revealed,
 * and a player who has no pass yet gets a masking bootstrap view from {@link #bootstrap}.
 */
public final class BaseFinderCuller {

    private static final int PATH_RADIUS = 24;
    private static final int PATH_NODES = 2500;
    private static final int SHELL = 2;
    private static final double EYE_EPSILON_SQ = 0.05d * 0.05d;
    private static final double VIEW_EPSILON_DEG = 15d; // third person cameras are only a few blocks from the eye
    private static final long VERSION_ONLY_INTERVAL_MS = 500L;
    private static final long PATH_MAX_AGE_MS = 2000L;
    private static final long HOLD_MAX_MS = 5000L;

    private record Hold(UUID worldId, double x, double y, double z, long deadlineMs) {
    }

    private final CullShip ship;
    private final PlatformPlayer player;
    private final OcclusionCullingInstance occlusion;
    private final DataProvider provider;
    private final PassSight sight = new PassSight();
    private final RevealDelta delta = new RevealDelta();
    private final Object publishLock = new Object();

    // written by the main thread (bootstrap / release), read by the cull thread and the network threads
    private volatile FreecamView view;
    private volatile int epoch;
    private volatile Hold hold;

    // cull thread only
    private int passEpoch = -1;
    private ProtectionState protection;
    private int protectionY, deepY;
    private PackedSet lastCells;
    private boolean stateKnown;
    private UUID lastWorldId;
    private double lastEyeX, lastEyeY, lastEyeZ, lastYaw, lastPitch;
    private boolean lastLookingUp;
    private final TerrainTracker terrainTracker = new TerrainTracker();
    private int lastVersion, lastTerrainFloor;
    private long lastPassMs;
    private boolean pathKnown, openPath;
    private long pathMs;
    private int pathX, pathY, pathZ;

    public BaseFinderCuller(CullShip ship, PlatformPlayer player, OcclusionCullingInstance occlusion, DataProvider provider) {
        this.ship = ship;
        this.player = player;
        this.occlusion = occlusion;
        this.provider = provider;
    }

    /** @return the current view, or null if the player is not protected. Safe to call from any thread. */
    public FreecamView view() {
        return this.view;
    }

    // ── main thread API ──────────────────────────────────────────────────

    /**
     * (Re)initialises the player for a location, called by the platform on join, teleport, respawn and world
     * change before the chunks of the new location are sent. Publishes a view which masks everything except the
     * sphere around the player (fail closed, only skipped deep below {@code deep-deactivation-y}); the first
     * pass on the cull thread replaces it with the real result and the chunks which differ are sent again.
     *
     * <p>
     * Terrain Protection is fail closed here too: a player below {@code ceiling-y} gets the fake surface until the
     * first pass on the cull thread has decided ({@link TerrainTracker}), the main thread does not look at blocks.
     *
     * @param waitForTarget true for teleports: the cull thread ignores the (old) live position of the player until
     *                      it arrived at the target, so it can't overwrite the bootstrap with a view of the old place
     */
    public void bootstrap(PlatformWorld world, double x, double y, double z, boolean waitForTarget) {
        PlayerCullingConfig.Freecam c = this.ship.getConfig().getDelegate().culling.freecam;
        int terrainFloor = terrainCapable(c, world) && y < c.ceilingY
                ? TerrainSeal.stepFloor(floor(y)) : FreecamView.NO_TERRAIN;
        synchronized (this.publishLock) {
            this.epoch++;
            this.hold = waitForTarget
                    ? new Hold(world.getWorldId(), x, y, z, System.currentTimeMillis() + HOLD_MAX_MS) : null;
            boolean active = y >= c.deepDeactivationY;
            this.view = new FreecamView(world.getWorldId(), active, floor(x), floor(y), floor(z), c.revealRadius,
                    Set.of(), terrainFloor);
        }
    }

    private static boolean terrainCapable(PlayerCullingConfig.Freecam c, PlatformWorld world) {
        return c.terrainProtection && c.smartFill && world.isOverworld();
    }

    /**
     * Stops protecting the player and sends the real chunks again. Used when the player leaves the protected
     * worlds or the culling is switched off (the cull thread stops, so a view would go stale).
     */
    public void release() {
        FreecamView old;
        synchronized (this.publishLock) {
            this.epoch++;
            this.hold = null;
            old = this.view;
            this.view = null;
        }
        if (old != null && (old.active || old.terrainFloorY != FreecamView.NO_TERRAIN)) {
            this.player.resendBaseFinderSurroundings(this.player.getWorld());
        }
    }

    // ── cull thread ──────────────────────────────────────────────────────

    /** One pass, called from {@link CullPlayer#cull()} on the cull thread. */
    void cull() {
        if (!this.ship.isBaseFinderAvailable()) {
            return;
        }
        PlayerCullingConfig.Freecam c = this.ship.getConfig().getDelegate().culling.freecam;
        PlatformWorld world = this.player.getWorld();
        if (!c.worlds.contains(world.getName())) {
            if (this.view != null) {
                this.view = null; // other world: its chunks are sent fresh anyway
            }
            return;
        }
        int epoch = this.epoch;
        if (epoch != this.passEpoch) {
            this.resetPassState();
            this.passEpoch = epoch;
        }
        if (this.lastWorldId != null && !this.lastWorldId.equals(world.getWorldId())) {
            this.resetPassState(); // world changed without a bootstrap: nothing of the old world may carry over
            this.lastWorldId = null;
        }

        Vec3d pos = this.player.getPosition();
        Hold hold = this.hold;
        if (hold != null) {
            boolean arrived = hold.worldId().equals(world.getWorldId())
                    && square(pos.getX() - hold.x()) + square(pos.getY() - hold.y()) + square(pos.getZ() - hold.z()) <= 4d;
            if (!arrived && System.currentTimeMillis() < hold.deadlineMs()) {
                return; // teleport pending: keep the bootstrap view
            }
            if (this.hold == hold) {
                this.hold = null;
            }
        }

        this.provider.world(world);
        int bx = floor(pos.getX()), by = floor(pos.getY()), bz = floor(pos.getZ());
        if (!this.provider.isChunkComputed(bx, bz)) {
            return; // own chunk not ready: the bootstrap view masks everything meanwhile
        }

        Vec3d eye = this.player.getEyePosition();
        double yaw = this.player.getYaw(), pitch = this.player.getPitch();
        boolean lookingUp = pitch < -45;
        int version = world.getBlockCullVersion();
        long now = System.currentTimeMillis();
        UUID worldId = world.getWorldId();

        // Terrain Protection, cheap part (no world access): start state, rising floor, leaving it at the ceiling
        boolean terrainCapable = terrainCapable(c, world);
        if (terrainCapable) {
            if (!this.terrainTracker.begun()) {
                this.terrainTracker.begin(pos.getY(), c.ceilingY);
            }
            this.terrainTracker.step(pos.getY(), c.ceilingY);
        } else if (this.terrainTracker.begun()) {
            this.terrainTracker.clear();
        }
        boolean probeDue = terrainCapable && this.terrainTracker.probeDue(now, version);
        int terrain = terrainCapable ? this.terrainTracker.floor() : FreecamView.NO_TERRAIN;

        // 1. skip the pass if nothing relevant changed (same idea as culling.blocks.skip-when-still)
        if (c.revealSkipWhenStill && this.stateKnown && !probeDue && worldId.equals(this.lastWorldId)
                && terrain == this.lastTerrainFloor && lookingUp == this.lastLookingUp) {
            double ex = eye.getX() - this.lastEyeX, ey = eye.getY() - this.lastEyeY, ez = eye.getZ() - this.lastEyeZ;
            boolean eyeMoved = ex * ex + ey * ey + ez * ez > EYE_EPSILON_SQ;
            double dyaw = Math.abs(((yaw - this.lastYaw) % 360d + 540d) % 360d - 180d);
            boolean turned = c.revealThirdPerson
                    && (dyaw > VIEW_EPSILON_DEG || Math.abs(pitch - this.lastPitch) > VIEW_EPSILON_DEG);
            if (!eyeMoved && !turned) {
                if (version == this.lastVersion) {
                    return;
                }
                if (now - this.lastPassMs < VERSION_ONLY_INTERVAL_MS) {
                    return; // terrain changes somewhere: don't re-run for every one of them
                }
            }
        }

        this.sight.begin(world, eye, c.revealThirdPerson);
        double feetY = pos.getY();

        // Terrain Protection, the sealed check: a flood through the occlusion cache, never through Bukkit
        if (probeDue) {
            this.sight.unknown = false;
            TerrainSeal.Verdict verdict = TerrainSeal.probe(bx, by, bz, c.ceilingY, this.sight::isOpen,
                    () -> this.sight.unknown);
            this.terrainTracker.record(verdict, now, version, feetY);
            terrain = this.terrainTracker.floor();
        }

        // 2. on/off state; the open path check floods through the occlusion cache instead of the Bukkit API
        if (this.protection == null || this.protectionY != c.protectionY || this.deepY != c.deepDeactivationY) {
            this.protection = new ProtectionState(c.protectionY, c.deepDeactivationY);
            this.protectionY = c.protectionY;
            this.deepY = c.deepDeactivationY;
        }
        boolean openPath = false;
        if (c.raycastActivation && !lookingUp && feetY < c.protectionY && feetY >= c.deepDeactivationY) {
            boolean stale = !this.pathKnown || now - this.pathMs > PATH_MAX_AGE_MS
                    || Math.abs(bx - this.pathX) + Math.abs(by - this.pathY) + Math.abs(bz - this.pathZ) >= 4;
            if (stale) {
                this.sight.unknown = false;
                boolean reached = RevealField.flood(bx, by, bz, PATH_RADIUS, PATH_NODES, c.protectionY,
                        this.sight::isOpen).reachedTarget();
                if (reached || !this.sight.unknown) {
                    this.openPath = reached;
                } else if (!this.pathKnown) {
                    this.openPath = true; // chunk data missing and no earlier answer: protect (fail closed)
                } // else: keep the earlier answer until the data is there
                this.pathKnown = true;
                this.pathMs = now;
                this.pathX = bx;
                this.pathY = by;
                this.pathZ = bz;
            }
            openPath = this.openPath;
        }
        this.protection.update(feetY, lookingUp && c.raycastActivation, openPath);
        boolean active = this.protection.isActive();

        // 3. what the player can see
        Set<Long> reveal = Set.of();
        PackedSet cells = null;
        if (active) {
            int topCell = Math.min(c.ceilingY + 2, world.getMaxY() - 1);
            OcclusionReveal.Result result = OcclusionReveal.visibleCells(bx, by, bz, c.revealRadius,
                    c.revealMaxDistance, c.revealMaxCells, c.revealMaxCells * 4, world.getMinY(), topCell, this.sight);
            cells = this.delta.withGrace(result.cells(), this.lastCells, c.revealHideDelayCycles);
            reveal = RevealField.withShell(cells, SHELL);
        } else {
            this.delta.clear();
        }

        // 4. publish, then ask for the chunks which changed (in this order: the rewriting must see the new view)
        FreecamView next = new FreecamView(worldId, active, bx, by, bz, c.revealRadius, reveal, terrain);
        FreecamView old;
        synchronized (this.publishLock) {
            if (this.epoch != epoch) {
                return; // bootstrap / release happened during the pass, this result is outdated
            }
            old = this.view;
            if (old == null || !old.worldId.equals(next.worldId) || old.nearRadius != next.nearRadius
                    || !old.sameReveal(next)) {
                this.view = next;
            } else {
                old = null; // unchanged, keep the published object
            }
        }
        if (old != null) {
            this.requestResends(world, old, next, c);
        }
        this.lastCells = cells;
        this.stateKnown = true;
        this.lastWorldId = worldId;
        this.lastEyeX = eye.getX();
        this.lastEyeY = eye.getY();
        this.lastEyeZ = eye.getZ();
        this.lastYaw = yaw;
        this.lastPitch = pitch;
        this.lastLookingUp = lookingUp;
        this.lastVersion = version;
        this.lastTerrainFloor = terrain;
        this.lastPassMs = now;
    }

    private void requestResends(PlatformWorld world, FreecamView old, FreecamView next, PlayerCullingConfig.Freecam c) {
        if (!old.worldId.equals(next.worldId)) {
            return; // new world: every chunk is sent fresh
        }
        if (RevealDelta.needsFullResend(old, next)) {
            this.player.resendBaseFinderSurroundings(world);
            return;
        }
        PackedSet chunks = RevealDelta.chunksOfChange(old, next, c.ceilingY);
        if (!chunks.isEmpty()) {
            long[] keys = new long[chunks.size()];
            int[] index = {0};
            chunks.forEachLong(key -> keys[index[0]++] = key);
            this.player.resendBaseFinderChunks(world, keys);
        }
    }

    private void resetPassState() {
        this.protection = null;
        this.lastCells = null;
        this.stateKnown = false;
        this.pathKnown = false;
        this.openPath = false;
        this.terrainTracker.clear();
        this.delta.clear();
    }

    private static int floor(double value) {
        return (int) Math.floor(value);
    }

    private static double square(double value) {
        return value * value;
    }

    /**
     * {@link OcclusionReveal.Sight} on top of the voxel cache and the occlusion raycaster of the player: a cell
     * is open if one of its 2x2x2 voxels is not an opaque full cube (same rule as the block culling), and
     * visible if the raycaster sees one of its faces from the first person camera or a third person camera.
     */
    private final class PassSight implements OcclusionReveal.Sight {

        private final Vec3d eye = new Vec3d(0, 0, 0);
        private final Vec3d back = new Vec3d(0, 0, 0);
        private final Vec3d front = new Vec3d(0, 0, 0);
        private double eyeX, eyeY, eyeZ;
        private boolean backReady, frontReady, third;
        private int minY, maxY;
        /** Set when a cell of a chunk without occlusion data was asked for (and answered "closed"). */
        boolean unknown;

        void begin(PlatformWorld world, Vec3d eyePos, boolean thirdPerson) {
            this.eyeX = eyePos.getX();
            this.eyeY = eyePos.getY();
            this.eyeZ = eyePos.getZ();
            this.eye.set(this.eyeX, this.eyeY, this.eyeZ).mul(2);
            this.backReady = false;
            this.frontReady = false;
            this.third = thirdPerson;
            this.minY = world.getMinY();
            this.maxY = world.getMaxY();
            this.unknown = false;
        }

        @Override
        public boolean isOpen(int x, int y, int z) {
            if (y < this.minY || y >= this.maxY) {
                return false;
            }
            if (!BaseFinderCuller.this.provider.isChunkComputed(x, z)) {
                this.unknown = true;
                return false;
            }
            int baseX = x << 1, baseY = y << 1, baseZ = z << 1;
            for (int i = 0; i < 2; i++) {
                for (int j = 0; j < 2; j++) {
                    for (int k = 0; k < 2; k++) {
                        if (!BaseFinderCuller.this.provider.isOpaqueFullCube(baseX + i, baseY + j, baseZ + k)) {
                            return true;
                        }
                    }
                }
            }
            return false;
        }

        @Override
        public boolean isVisible(int x, int y, int z) {
            // The box is 0.1 voxel smaller on the max sides: the raycaster only targets the max faces of a box
            // whose size is not a whole number of voxels, so an exact 2 voxel cell would never be seen from
            // the +x/+y/+z side (cells west/north/below the eye). The cull code for blocks has the same quirk.
            double minX = x * 2d, minYd = y * 2d, minZ = z * 2d;
            double maxX = minX + 1.9d, maxYd = minYd + 1.9d, maxZ = minZ + 1.9d;
            OcclusionCullingInstance occ = BaseFinderCuller.this.occlusion;
            if (occ.isAABBVisible(minX, minYd, minZ, maxX, maxYd, maxZ, this.eye)) {
                return true;
            }
            if (!this.third) {
                return false;
            }
            if (!this.backReady) {
                this.back.set(this.eyeX, this.eyeY, this.eyeZ);
                ClientsideUtil.addPlayerViewOffset(this.back, BaseFinderCuller.this.player, CameraMode.THIRD_PERSON_BACK);
                this.back.mul(2);
                this.backReady = true;
            }
            if (occ.isAABBVisible(minX, minYd, minZ, maxX, maxYd, maxZ, this.back)) {
                return true;
            }
            if (!this.frontReady) {
                this.front.set(this.eyeX, this.eyeY, this.eyeZ);
                ClientsideUtil.addPlayerViewOffset(this.front, BaseFinderCuller.this.player, CameraMode.THIRD_PERSON_FRONT);
                this.front.mul(2);
                this.frontReady = true;
            }
            return occ.isAABBVisible(minX, minYd, minZ, maxX, maxYd, maxZ, this.front);
        }
    }
}
