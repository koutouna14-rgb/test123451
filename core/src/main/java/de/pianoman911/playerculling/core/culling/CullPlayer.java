package de.pianoman911.playerculling.core.culling;


import de.pianoman911.playerculling.core.occlusion.OcclusionCullingInstance;
import de.pianoman911.playerculling.core.provider.ChunkOcclusionDataProvider;
import de.pianoman911.playerculling.core.util.CameraMode;
import de.pianoman911.playerculling.core.util.ClientsideUtil;
import de.pianoman911.playerculling.platformcommon.AABB;
import de.pianoman911.playerculling.platformcommon.cache.DataProvider;
import de.pianoman911.playerculling.platformcommon.platform.entity.PlatformEntity;
import de.pianoman911.playerculling.platformcommon.platform.entity.PlatformPlayer;
import de.pianoman911.playerculling.platformcommon.config.PlayerCullingConfig;
import de.pianoman911.playerculling.platformcommon.platform.world.PlatformWorld;
import de.pianoman911.playerculling.platformcommon.util.BlockPosLong;
import de.pianoman911.playerculling.platformcommon.util.FastStack;
import de.pianoman911.playerculling.platformcommon.vector.Vec3d;
import org.jetbrains.annotations.Unmodifiable;

import java.util.Arrays;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;

public final class CullPlayer {

    private static final double MAX_ANGLE = Math.toRadians(90D); // 90 degrees, impossible fov, but we can't detect the real fov

    // Minecraft related magic values
    private static final double BLINDNESS_DISTANCE_SQUARED = 6 * 6;
    private static final double DARKNESS_DISTANCE_SQUARED = 16 * 16;
    private static final long DARKNESS_MIN_MS = 2000;
    private static final long BLINDNESS_FADE_OUT_TICKS = 25;
    private static final long DARKNESS_FADE_OUT_TICKS = 30;

    private final CullShip ship;
    private final PlatformPlayer player;
    private final OcclusionCullingInstance cullingInstance;
    private final DataProvider provider = new ChunkOcclusionDataProvider(this);
    private final BaseFinderCuller baseFinder;
    private long lastBaseFinderError = 0L;

    private final FastStack<PlatformEntity> tracked; // players and cullable non-player entities
    private final Vec3d viewerPosition = new Vec3d(0, 0, 0);
    private final Vec3d viewerDirection = new Vec3d(0, 0, 0);
    private final Vec3d viewerBack = new Vec3d(0, 0, 0);
    private final Vec3d viewerFront = new Vec3d(0, 0, 0);

    private final Set<UUID> hidden = ConcurrentHashMap.newKeySet();
    private final Set<UUID> toRemove = new HashSet<>(); // diff queue for hidden players
    // non-player entities (e.g. villagers) which are currently part of the hidden set,
    // mapped to the last cull cycle in which they were seen. Used to drop entities which are gone.
    private final Map<UUID, Integer> hiddenEntities = new ConcurrentHashMap<>();

    // block culling (chests, crafting tables, ...): packed positions of the blocks which are currently
    // hidden from this player (the client sees air there)
    private static final int[][] FACES = {{1, 0, 0}, {-1, 0, 0}, {0, 1, 0}, {0, -1, 0}, {0, 0, 1}, {0, 0, -1}};
    private final Set<Long> hiddenBlocks = ConcurrentHashMap.newKeySet();
    private final Vec3d blockEye = new Vec3d(0, 0, 0);
    private final Vec3d blockBack = new Vec3d(0, 0, 0);
    private final Vec3d blockFront = new Vec3d(0, 0, 0);
    private final LongBuffer blocksToHide = new LongBuffer();
    private final LongBuffer blocksToReveal = new LongBuffer();
    private PlatformWorld blockWorld;
    private boolean blockBackReady;
    private boolean blockFrontReady;
    // state of the last block pass, used to skip work while nothing changed
    private static final double EYE_EPSILON_SQ = 0.05d * 0.05d;
    private static final double VIEW_EPSILON_DEG = 1.0d;
    private boolean blockStateKnown;
    private double lastBlockEyeX, lastBlockEyeY, lastBlockEyeZ, lastBlockYaw, lastBlockPitch;
    private int lastBlockVersion;
    private int blockSettleCycles;
    private int blockCycle;
    private int pendingAge;
    // blocks which were not visible in the last processed cycles, mapped to the amount of cycles in a row
    private final Map<Long, Integer> pendingHide = new ConcurrentHashMap<>();
    private volatile boolean blocksDirty = true; // set from other threads, e.g. when a chunk is (re)sent
    // blocks which were already camouflaged inside a chunk packet (chunk packet camouflage), queued from the main
    // thread and merged into hiddenBlocks by the cull thread, so the normal pass reveals them once they are visible
    private final ConcurrentLinkedQueue<PacketHidden> packetHidden = new ConcurrentLinkedQueue<>();

    private record PacketHidden(PlatformWorld world, long chunkKey, long[] blocks) {
    }

    private boolean cullingEnabled = true;
    private boolean spectating = false;
    private long lastDarkness = -1;
    private long lastRaySteps = 0L;
    private int cullCycle = 0;

    public CullPlayer(CullShip ship, PlatformPlayer player) {
        this.ship = ship;
        this.player = player;
        this.cullingInstance = new OcclusionCullingInstance(this.provider);
        this.baseFinder = new BaseFinderCuller(ship, player, this.cullingInstance, this.provider);
        this.provider.world(player.getWorld());
        this.tracked = new FastStack<>(player.getWorld().getPlayerCount());
    }

    /**
     * @param dir normalized direction vector
     */
    public static boolean isInnerAngle(Vec3d targetPos, Vec3d selfPos, Vec3d dir) {
        return isInnerAngle(
                targetPos.x, targetPos.y, targetPos.z,
                selfPos.x, selfPos.y, selfPos.z,
                dir.x, dir.y, dir.z
        );
    }

    /**
     * @param dirX normalized direction vector coord x
     * @param dirY normalized direction vector coord y
     * @param dirZ normalized direction vector coord z
     */
    public static boolean isInnerAngle(
            double targetX, double targetY, double targetZ,
            double selfX, double selfY, double selfZ,
            double dirX, double dirY, double dirZ
    ) {
        return angle(
                targetX, targetY, targetZ,
                selfX, selfY, selfZ,
                dirX, dirY, dirZ
        ) <= MAX_ANGLE;
    }

    /**
     * @param dir normalized direction vector
     */
    public static double angle(Vec3d targetPos, Vec3d selfPos, Vec3d dir) {
        return angle(
                targetPos.x, targetPos.y, targetPos.z,
                selfPos.x, selfPos.y, selfPos.z,
                dir.x, dir.y, dir.z
        );
    }

    /**
     * @param dirX normalized direction vector coord x
     * @param dirY normalized direction vector coord y
     * @param dirZ normalized direction vector coord z
     */
    public static double angle(
            double targetX, double targetY, double targetZ,
            double selfX, double selfY, double selfZ,
            double dirX, double dirY, double dirZ
    ) {
        double targetVecX = targetX - selfX;
        double targetVecY = targetY - selfY;
        double targetVecZ = targetZ - selfZ;
        double targetVecDotDir = targetVecX * dirX + targetVecY * dirY + targetVecZ * dirZ;
        double targetVecLengthSqrt = targetVecX * targetVecX + targetVecY * targetVecY + targetVecZ * targetVecZ;
        // skip multiplying length of targetVec by length of direction as we assume direction is normalized
        return Math.acos(targetVecDotDir / Math.sqrt(targetVecLengthSqrt));
    }

    public void cull() {
        synchronized (this) {
            this.cull0();
            try {
                this.cullBlocks();
            } catch (RuntimeException exception) {
                // never let block culling break player culling
                this.blockCullingFailed(exception);
            }
            try {
                this.baseFinder.cull(); // Base Finder (Anti-FreeCam): same thread, same occlusion data and raycaster
            } catch (RuntimeException exception) {
                this.baseFinderFailed(exception);
            }
            this.lastRaySteps = this.cullingInstance.getAndResetRaySteps();
        }
        synchronized (this.toRemove) {
            this.hidden.removeAll(this.toRemove);
            this.toRemove.clear();
        }
    }

    private void cull0() {
        PlatformWorld world = this.player.getWorld();
        if (this.isCullingBypassed(world)) {
            this.resetHidden();
            return;
        }

        List<PlatformPlayer> playersInWorld = world.getPlayers();
        Collection<PlatformEntity> entitiesInWorld = world.getCullableEntities();
        if (playersInWorld.size() <= 1 && entitiesInWorld.isEmpty()) {
            this.clearHiddenEntities();
            return; // No need to cull if no other players or cullable entities are in the world
        }
        this.provider.world(world);
        Vec3d eye = this.player.getEyePosition();

        boolean blindness;
        boolean darkness;

        if (this.player.getBlindnessTicks() != -1) {
            blindness = this.player.getBlindnessTicks() > BLINDNESS_FADE_OUT_TICKS;
        } else {
            blindness = false;
        }

        if ((this.player.getDarknessTicks() != -1)) {
            if (this.lastDarkness == -1) {
                this.lastDarkness = System.currentTimeMillis();
            }
            darkness = (System.currentTimeMillis() - this.lastDarkness > DARKNESS_MIN_MS) && this.player.getDarknessTicks() > DARKNESS_FADE_OUT_TICKS;
        } else {
            this.lastDarkness = -1;
            darkness = false;
        }

        int trackingDist = this.provider.getPlayerViewDistance();
        if (trackingDist <= 0) { // No view distance set
            this.resetHidden();
            return;
        }
        this.tracked.grow(playersInWorld.size() + entitiesInWorld.size()); // Ensure tracked stack capacity
        int cycle = ++this.cullCycle;

        double trackingDistSq = trackingDist * trackingDist;

        double nametagVisibilityDistSq = this.ship.getConfig().getDelegate().culling.getNametagVisibilityDistanceSquared();

        for (PlatformPlayer worldPlayer : playersInWorld) {
            if (worldPlayer == this.player) {
                continue;
            }

            double distSq = eye.distanceSquared(worldPlayer.getPosition());
            boolean nameTag = distSq <= nametagVisibilityDistSq && this.player.canSeeNameTag(worldPlayer);

            if (
                    worldPlayer.isGlowing() || // Glowing player
                            !worldPlayer.isSneaking() && nameTag // Name tag visible and not sneaking
            ) { // Always visible
                this.unhide(worldPlayer, distSq <= trackingDistSq);
            } else if (
                    distSq < trackingDistSq && // In regular tracking distance
                            (!blindness || distSq < BLINDNESS_DISTANCE_SQUARED) && // In blindness distance
                            (!darkness || distSq < DARKNESS_DISTANCE_SQUARED) // In darkness distance
            ) { // cull
                this.tracked.push(worldPlayer);
            } else { // not visible
                this.hidden.add(worldPlayer.getUniqueId());
            }
        }

        for (PlatformEntity entity : entitiesInWorld) {
            double distSq = eye.distanceSquared(entity.getPosition());

            if (entity.isGlowing()) { // Glowing entity, always visible
                this.unhideEntity(entity, distSq <= trackingDistSq);
            } else if (distSq >= trackingDistSq) {
                // Out of the tracking range, the server doesn't send it anyway. Don't keep it in the hidden set,
                // otherwise it would grow with every entity of the world.
                this.unhideEntity(entity, false);
            } else if ((blindness && distSq >= BLINDNESS_DISTANCE_SQUARED)
                    || (darkness && distSq >= DARKNESS_DISTANCE_SQUARED)) { // not visible
                this.hideEntity(entity, cycle);
            } else { // cull
                this.tracked.push(entity);
            }
        }

        if (this.tracked.isEmpty()) { // Nothing to cull
            this.pruneHiddenEntities(cycle);
            return;
        }

        // Refresh positions
        this.viewerPosition.set(eye.getX(), eye.getY(), eye.getZ()).mul(2);
        this.viewerDirection.set(this.player.getDirection());
        double inverseViewerDirX = -this.viewerDirection.x;
        double inverseViewerDirY = -this.viewerDirection.y;
        double inverseViewerDirZ = -this.viewerDirection.z;

        boolean backPos = false;
        boolean frontPos = false;

        while (this.tracked.hasEntries()) {
            PlatformEntity target = this.tracked.pop();
            if (target == null) {
                continue;
            }
            AABB trackedBox = target.getBoundingBox();

            // For 2x2x2 Shapes
            double aabbMinX = trackedBox.minX() * 2d;
            double aabbMinY = trackedBox.minY() * 2d;
            double aabbMinZ = trackedBox.minZ() * 2d;
            double aabbMaxX = trackedBox.maxX() * 2d;
            double aabbMaxY = trackedBox.maxY() * 2d;
            double aabbMaxZ = trackedBox.maxZ() * 2d;
            double aabbCenterX = aabbMinX + (aabbMaxX - aabbMinX) / 2;
            double aabbCenterY = aabbMinY + (aabbMaxY - aabbMinY) / 2;
            double aabbCenterZ = aabbMinZ + (aabbMaxZ - aabbMinZ) / 2;

            // Check if the player is in the view frustum, if, so we can cull it
            boolean mainInner = isInnerAngle(
                    aabbCenterX, aabbCenterY, aabbCenterZ,
                    this.viewerPosition.x, this.viewerPosition.y, this.viewerPosition.z,
                    this.viewerDirection.x, this.viewerDirection.y, this.viewerDirection.z
            );

            // First person view
            boolean canSee = mainInner && this.cullingInstance.isAABBVisible(
                    aabbMinX, aabbMinY, aabbMinZ, aabbMaxX, aabbMaxY, aabbMaxZ, this.viewerPosition);
            if (!canSee) {
                if (!backPos) {
                    this.viewerBack.set(eye.getX(), eye.getY(), eye.getZ());
                    ClientsideUtil.addPlayerViewOffset(this.viewerBack, this.player, CameraMode.THIRD_PERSON_BACK);
                    this.viewerBack.mul(2);
                    backPos = true;
                }
                boolean secondaryInner = isInnerAngle(
                        aabbCenterX, aabbCenterY, aabbCenterZ,
                        this.viewerBack.x, this.viewerBack.y, this.viewerBack.z,
                        this.viewerDirection.x, this.viewerDirection.y, this.viewerDirection.z
                );

                // Third person view from back
                canSee = secondaryInner && this.cullingInstance.isAABBVisible(
                        aabbMinX, aabbMinY, aabbMinZ,
                        aabbMaxX, aabbMaxY, aabbMaxZ,
                        this.viewerBack
                );
                if (!canSee) {
                    if (!frontPos) {
                        this.viewerFront.set(eye.getX(), eye.getY(), eye.getZ());
                        ClientsideUtil.addPlayerViewOffset(this.viewerFront, this.player, CameraMode.THIRD_PERSON_FRONT);
                        this.viewerFront.mul(2);
                        frontPos = true;
                    }
                    boolean tertiaryInner = isInnerAngle(
                            aabbCenterX, aabbCenterY, aabbCenterZ,
                            this.viewerFront.x, this.viewerFront.y, this.viewerFront.z,
                            inverseViewerDirX, inverseViewerDirY, inverseViewerDirZ);

                    // Third person view from front
                    canSee = tertiaryInner && this.cullingInstance.isAABBVisible(
                            aabbMinX, aabbMinY, aabbMinZ,
                            aabbMaxX, aabbMaxY, aabbMaxZ,
                            this.viewerFront
                    );
                }
            }

            if (target instanceof PlatformPlayer targetPlayer) {
                if (canSee) {
                    this.unhide(targetPlayer, true);
                } else {
                    this.hidden.add(target.getUniqueId());
                }
            } else if (canSee) {
                this.unhideEntity(target, true);
            } else {
                this.hideEntity(target, cycle);
            }
        }
        this.pruneHiddenEntities(cycle);
    }

    private boolean isCullingBypassed(PlatformWorld world) {
        return !this.cullingEnabled
                || this.player.shouldPreventCulling()
                || this.player.isSpectator()
                || this.spectating
                || this.player.hasPermission("playerculling.bypass", false)
                || this.ship.getConfig().getDelegate().culling.blacklistedWorlds.contains(world.getKey());
    }

    private void baseFinderFailed(RuntimeException exception) {
        long now = System.currentTimeMillis();
        if (now - this.lastBaseFinderError > 10_000L) { // the pass runs every cycle, don't flood the log
            this.lastBaseFinderError = now;
            org.slf4j.LoggerFactory.getLogger("PlayerCulling").error("Error in the Base Finder pass", exception);
        }
    }

    /**
     * @return the Base Finder (Anti-FreeCam) of this player, which runs inside {@link #cull()}
     */
    public BaseFinderCuller getBaseFinder() {
        return this.baseFinder;
    }

    private void blockCullingFailed(RuntimeException exception) {
        org.slf4j.LoggerFactory.getLogger("PlayerCulling").error("Error while culling blocks", exception);
    }

    /**
     * Hides configured blocks (chests, crafting tables, ...) which are occluded from the viewer.
     * A block is visible if at least one of its open neighbour cells can be seen from the first person camera
     * or one of the two third person cameras. Blocks without any open neighbour are always hidden.
     */
    private void cullBlocks() {
        PlatformWorld world = this.player.getWorld();
        if (this.blockWorld != world) {
            this.hiddenBlocks.clear(); // new world, the client dropped the old state already
            this.pendingHide.clear();
            this.blockWorld = world;
            this.blockStateKnown = false;
        }

        // blocks the chunk packet already sent as camouflage count as hidden, so they get revealed when visible
        PacketHidden fromPacket;
        while ((fromPacket = this.packetHidden.poll()) != null) {
            if (fromPacket.world() == world) {
                for (long packed : fromPacket.blocks()) {
                    this.hiddenBlocks.add(packed);
                }
            }
        }

        PlayerCullingConfig.Blocks config = this.ship.getConfig().getDelegate().culling.blocks;
        if (!config.enabled || !world.hasCullableBlocks() || this.isCullingBypassed(world)) {
            this.revealAllBlocks();
            this.blockStateKnown = false;
            return;
        }

        this.provider.world(world);
        int viewDistance = Math.min(this.provider.getPlayerViewDistance(), config.maxDistance);
        if (viewDistance <= 0) {
            this.revealAllBlocks();
            this.blockStateKnown = false;
            return;
        }
        double maxDistSq = (double) viewDistance * viewDistance;
        double minDistSq = config.getMinHideDistanceSquared();
        int farInterval = Math.max(1, config.farUpdateInterval);
        double farDistance = config.farDistance;
        boolean limitFar = farInterval > 1 && farDistance > 0;
        double thirdDistance = config.thirdPersonDistance;
        int hideDelay = Math.max(1, config.hideDelayCycles);
        boolean limitThird = thirdDistance > 0;
        double thirdDistSq = thirdDistance * thirdDistance;

        Vec3d eye = this.player.getEyePosition();

        // 1. skip the pass if nothing relevant changed
        boolean forced = this.blocksDirty;
        this.blocksDirty = false;
        int version = world.getBlockCullVersion();
        double yaw = this.player.getYaw();
        double pitch = this.player.getPitch();
        boolean full = true;
        boolean nearOnly = false;
        if (config.skipWhenStill && this.blockStateKnown && !forced) {
            double ex = eye.getX() - this.lastBlockEyeX;
            double ey = eye.getY() - this.lastBlockEyeY;
            double ez = eye.getZ() - this.lastBlockEyeZ;
            boolean eyeMoved = ex * ex + ey * ey + ez * ez > EYE_EPSILON_SQ;
            boolean changed = eyeMoved || version != this.lastBlockVersion;
            if (changed) {
                this.blockSettleCycles = farInterval; // far chunks are staggered, let them catch up
                this.pendingAge = 0;
            } else if (this.blockSettleCycles > 0) {
                this.blockSettleCycles--;
            } else if (!this.pendingHide.isEmpty() && this.pendingAge++ < hideDelay * farInterval + 2) {
                // blocks are waiting to be hidden, keep processing until they are decided
            } else {
                this.pendingHide.clear(); // stale entries (block removed, out of range) must not block the skip
                // The third person cameras depend on where the player looks, but only for near blocks
                double dyaw = Math.abs(((yaw - this.lastBlockYaw) % 360d + 540d) % 360d - 180d);
                boolean turned = limitThird && (dyaw > VIEW_EPSILON_DEG
                        || Math.abs(pitch - this.lastBlockPitch) > VIEW_EPSILON_DEG);
                if (!turned) {
                    return; // nothing to do
                }
                full = false;
                nearOnly = true;
            }
        }
        if (full) {
            this.lastBlockEyeX = eye.getX();
            this.lastBlockEyeY = eye.getY();
            this.lastBlockEyeZ = eye.getZ();
            this.lastBlockVersion = version;
        }
        this.lastBlockYaw = yaw;
        this.lastBlockPitch = pitch;
        boolean sweepAll = !this.blockStateKnown || forced;
        this.blockStateKnown = true;
        int cycle = this.blockCycle++;

        this.blockEye.set(eye.getX(), eye.getY(), eye.getZ()).mul(2);
        this.blockBackReady = false;
        this.blockFrontReady = false;

        int eyeChunkX = (int) Math.floor(eye.getX()) >> 4;
        int eyeChunkZ = (int) Math.floor(eye.getZ()) >> 4;
        int chunkRadius = (viewDistance >> 4) + 1;

        this.blocksToHide.clear();
        this.blocksToReveal.clear();

        for (int chunkX = eyeChunkX - chunkRadius; chunkX <= eyeChunkX + chunkRadius; chunkX++) {
            for (int chunkZ = eyeChunkZ - chunkRadius; chunkZ <= eyeChunkZ + chunkRadius; chunkZ++) {
                Set<Long> blocks = world.getCullableBlocks(chunkX, chunkZ);
                if (blocks == null) {
                    continue;
                }

                // chunk level filters, 12 = about half the diagonal of a chunk column
                double cdx = (chunkX << 4) + 8 - eye.getX();
                double cdz = (chunkZ << 4) + 8 - eye.getZ();
                double chunkDist = Math.sqrt(cdx * cdx + cdz * cdz) - 12d;
                if (nearOnly && chunkDist > thirdDistance) {
                    continue;
                }
                // 4. far chunks only update every few cycles, spread over the cycles by chunk position
                if (limitFar && !sweepAll && chunkDist > farDistance
                        && Math.floorMod(chunkX * 31 + chunkZ + cycle, farInterval) != 0) {
                    continue;
                }

                for (long packed : blocks) {
                    int x = BlockPosLong.x(packed);
                    int y = BlockPosLong.y(packed);
                    int z = BlockPosLong.z(packed);

                    double dx = x + 0.5d - eye.getX();
                    double dy = y + 0.5d - eye.getY();
                    double dz = z + 0.5d - eye.getZ();
                    double distSq = dx * dx + dy * dy + dz * dz;
                    if (distSq > maxDistSq) {
                        this.pendingHide.remove(packed);
                        continue; // out of range, keep the current state
                    }
                    boolean near = !limitThird || distSq <= thirdDistSq;
                    if (nearOnly && !near) {
                        continue;
                    }

                    boolean visible = distSq < minDistSq || this.isBlockVisible(world, eye, packed, x, y, z, near);
                    if (visible) {
                        this.pendingHide.remove(packed);
                        if (this.hiddenBlocks.remove(packed)) {
                            this.blocksToReveal.add(packed);
                        }
                    } else if (!this.hiddenBlocks.contains(packed)) {
                        // hysteresis: only hide after it stayed invisible for a few cycles in a row
                        int streak = this.pendingHide.merge(packed, 1, Integer::sum);
                        if (streak >= hideDelay) {
                            this.pendingHide.remove(packed);
                            this.hiddenBlocks.add(packed);
                            this.blocksToHide.add(packed);
                        }
                    }
                }
            }
        }

        if (!this.blocksToHide.isEmpty() || !this.blocksToReveal.isEmpty()) {
            this.player.updateHiddenBlocks(world, this.blocksToHide.toArray(), this.blocksToReveal.toArray());
        }
    }

    private boolean isBlockVisible(PlatformWorld world, Vec3d eye, long packed, int x, int y, int z,
                                   boolean thirdPerson) {
        int mask = this.getOpenMask(world, packed, x, y, z);
        if (mask == 0) {
            return false; // fully enclosed
        }
        for (int i = 0; i < FACES.length; i++) {
            if ((mask & (1 << i)) == 0) {
                continue;
            }
            int[] face = FACES[i];
            if (this.isCellVisible(eye, x + face[0], y + face[1], z + face[2], thirdPerson)) {
                return true;
            }
        }
        return false;
    }

    /**
     * 3. Bit i is set if the neighbour cell in direction FACES[i] is open. Cached per block in the world and
     * invalidated when the terrain around the block changes.
     */
    private int getOpenMask(PlatformWorld world, long packed, int x, int y, int z) {
        int cached = world.getOpenMask(packed);
        if (cached != 0) {
            return cached & ~PlatformWorld.OPEN_MASK_VALID;
        }
        int version = world.getBlockCullVersion();
        int mask = 0;
        for (int i = 0; i < FACES.length; i++) {
            int[] face = FACES[i];
            int ny = y + face[1];
            if (ny >= world.getMinY() && ny < world.getMaxY() && this.isCellOpen(x + face[0], ny, z + face[2])) {
                mask |= 1 << i;
            }
        }
        if (world.getBlockCullVersion() == version) { // don't store a result which raced with a terrain change
            world.putOpenMask(packed, mask);
        }
        return mask;
    }

    // a cell is open if at least one of its 2x2x2 occlusion voxels is not an opaque full cube
    private boolean isCellOpen(int x, int y, int z) {
        int baseX = x << 1;
        int baseY = y << 1;
        int baseZ = z << 1;
        for (int i = 0; i < 2; i++) {
            for (int j = 0; j < 2; j++) {
                for (int k = 0; k < 2; k++) {
                    if (!this.provider.isOpaqueFullCube(baseX + i, baseY + j, baseZ + k)) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    private boolean isCellVisible(Vec3d eye, int x, int y, int z, boolean thirdPerson) {
        double minX = x * 2d;
        double minY = y * 2d;
        double minZ = z * 2d;
        double maxX = minX + 2d;
        double maxY = minY + 2d;
        double maxZ = minZ + 2d;

        // first person
        if (this.cullingInstance.isAABBVisible(minX, minY, minZ, maxX, maxY, maxZ, this.blockEye)) {
            return true;
        }
        if (!thirdPerson) {
            return false; // 2. far blocks: the cameras are only a few blocks from the eye, ignore them
        }
        // third person back
        if (!this.blockBackReady) {
            this.blockBack.set(eye.getX(), eye.getY(), eye.getZ());
            ClientsideUtil.addPlayerViewOffset(this.blockBack, this.player, CameraMode.THIRD_PERSON_BACK);
            this.blockBack.mul(2);
            this.blockBackReady = true;
        }
        if (this.cullingInstance.isAABBVisible(minX, minY, minZ, maxX, maxY, maxZ, this.blockBack)) {
            return true;
        }
        // third person front
        if (!this.blockFrontReady) {
            this.blockFront.set(eye.getX(), eye.getY(), eye.getZ());
            ClientsideUtil.addPlayerViewOffset(this.blockFront, this.player, CameraMode.THIRD_PERSON_FRONT);
            this.blockFront.mul(2);
            this.blockFrontReady = true;
        }
        return this.cullingInstance.isAABBVisible(minX, minY, minZ, maxX, maxY, maxZ, this.blockFront);
    }

    private void revealAllBlocks() {
        this.pendingHide.clear();
        if (this.hiddenBlocks.isEmpty()) {
            return;
        }
        long[] all = new long[this.hiddenBlocks.size()];
        int index = 0;
        for (long packed : this.hiddenBlocks) {
            if (index == all.length) {
                break; // grew in the meantime, the rest is handled by the next call
            }
            all[index++] = packed;
        }
        if (index != all.length) {
            all = Arrays.copyOf(all, index);
        }
        for (long packed : all) {
            this.hiddenBlocks.remove(packed);
        }
        PlatformWorld world = this.blockWorld;
        if (world != null) {
            this.player.updateHiddenBlocks(world, new long[0], all);
        }
    }

    /**
     * Must be called when the client (re)receives or drops a chunk: the real blocks are visible
     * client side again, so they are no longer hidden and will be hidden again on the next cull cycle.
     */
    public void forgetBlocksInChunk(int chunkX, int chunkZ) {
        this.blocksDirty = true; // new chunk data on the client: run a full pass, even if nothing is hidden yet
        long forgetKey = BlockPosLong.chunkKey(chunkX, chunkZ);
        this.packetHidden.removeIf(entry -> entry.chunkKey() == forgetKey); // older chunk packet, superseded
        this.pendingHide.keySet().removeIf(packed ->
                BlockPosLong.chunkKeyOfBlock(BlockPosLong.x(packed), BlockPosLong.z(packed)) == forgetKey);
        if (this.hiddenBlocks.isEmpty()) {
            return;
        }
        long chunkKey = BlockPosLong.chunkKey(chunkX, chunkZ);
        this.hiddenBlocks.removeIf(packed ->
                BlockPosLong.chunkKeyOfBlock(BlockPosLong.x(packed), BlockPosLong.z(packed)) == chunkKey);
    }

    /**
     * Chunk packet camouflage: the chunk packet which was just sent to this player already contained camouflage
     * instead of these blocks. Must be called after {@link #forgetBlocksInChunk(int, int)} of the same chunk.
     * The blocks are treated as hidden from the next cull pass on and get revealed as soon as they are visible.
     */
    public void markBlocksHiddenByPacket(PlatformWorld world, int chunkX, int chunkZ, long[] packedPositions) {
        if (packedPositions.length == 0) {
            return;
        }
        this.packetHidden.add(new PacketHidden(world, BlockPosLong.chunkKey(chunkX, chunkZ), packedPositions));
        this.blocksDirty = true;
    }

    /**
     * @return whether chunk packets for this player in the given world may contain camouflaged blocks, which is
     * only the case while block culling is active for this player
     */
    public boolean allowsChunkCamouflage(PlatformWorld world) {
        return this.ship.getConfig().getDelegate().culling.blocks.enabled && !this.isCullingBypassed(world);
    }

    /**
     * @return the amount of blocks (chests, crafting tables, ...) which are currently hidden from this player
     */
    public int getHiddenBlockCount() {
        return this.hiddenBlocks.size();
    }

    private static final class LongBuffer {

        private long[] data = new long[64];
        private int size;

        void add(long value) {
            if (this.size == this.data.length) {
                this.data = Arrays.copyOf(this.data, this.size * 2);
            }
            this.data[this.size++] = value;
        }

        void clear() {
            this.size = 0;
        }

        boolean isEmpty() {
            return this.size == 0;
        }

        long[] toArray() {
            return Arrays.copyOf(this.data, this.size);
        }
    }

    private void unhide(PlatformPlayer target, boolean directPairing) {
        if (this.hidden.remove(target.getUniqueId()) && directPairing) {
            this.player.addDirectPairing(target);
        }
    }

    private void hideEntity(PlatformEntity target, int cycle) {
        UUID entityId = target.getUniqueId();
        this.hidden.add(entityId);
        this.hiddenEntities.put(entityId, cycle);
    }

    private void unhideEntity(PlatformEntity target, boolean directPairing) {
        UUID entityId = target.getUniqueId();
        this.hiddenEntities.remove(entityId);
        if (this.hidden.remove(entityId) && directPairing) {
            this.player.addDirectEntityPairing(target);
        }
    }

    // forget hidden entities which were not part of the last cull cycle, they are unloaded/dead/in another world
    private void pruneHiddenEntities(int cycle) {
        if (this.hiddenEntities.isEmpty()) {
            return;
        }
        this.hiddenEntities.entrySet().removeIf(entry -> {
            if (entry.getValue() == cycle) {
                return false;
            }
            this.hidden.remove(entry.getKey());
            return true;
        });
    }

    private void clearHiddenEntities() {
        for (UUID entityId : this.hiddenEntities.keySet()) {
            this.hidden.remove(entityId);
        }
        this.hiddenEntities.clear();
    }

    public long getLastRaySteps() {
        return this.lastRaySteps;
    }

    public PlatformPlayer getPlatformPlayer() {
        return this.player;
    }

    public boolean isCullingEnabled() {
        return this.cullingEnabled;
    }

    public void setCullingEnabled(boolean cullingEnabled) {
        this.cullingEnabled = cullingEnabled;
        this.resetHidden();
    }

    @SuppressWarnings("BooleanMethodIsAlwaysInverted") // this is a getter
    public boolean isHidden(UUID playerId) {
        return this.hidden.contains(playerId);
    }

    /**
     * Sound ESP protection: a positional sound which is played at (or right next to) a hidden non-player entity,
     * like a villager or iron golem, would tell a sound radar mod where the entity is.
     *
     * @return true if the sound should not be sent to this viewer
     */
    public boolean isSoundOfHiddenEntity(double x, double y, double z) {
        if (this.hiddenEntities.isEmpty()) {
            return false; // hot path: nothing hidden
        }
        for (PlatformEntity entity : this.player.getWorld().getCullableEntities()) {
            if (!this.hiddenEntities.containsKey(entity.getUniqueId())) {
                continue;
            }
            Vec3d pos = entity.getPosition();
            double dx = pos.x - x, dy = pos.y - y, dz = pos.z - z;
            if (dx * dx + dy * dy + dz * dz <= 9d) { // within 3 blocks of the mob
                return true;
            }
        }
        return false;
    }

    /**
     * @return the amount of hidden players, hidden non-player entities are not included
     */
    public int getHiddenCount() {
        return Math.max(0, this.hidden.size() - this.hiddenEntities.size());
    }

    /**
     * @return the amount of hidden non-player entities, like villagers
     */
    public int getHiddenEntityCount() {
        return this.hiddenEntities.size();
    }

    /**
     * @return the ids of the hidden players, hidden non-player entities are not included
     */
    @Unmodifiable
    public Set<UUID> getHidden() {
        Set<UUID> players = new HashSet<>(this.hidden);
        players.removeAll(this.hiddenEntities.keySet());
        return Set.copyOf(players);
    }

    /**
     * @return the ids of the hidden non-player entities, like villagers
     */
    @Unmodifiable
    public Set<UUID> getHiddenEntities() {
        return Set.copyOf(this.hiddenEntities.keySet());
    }

    public void resetHidden() {
        this.hidden.clear();
        this.hiddenEntities.clear();
        this.revealAllBlocks();
        this.blocksDirty = true;
    }

    public DataProvider getProvider() {
        return this.provider;
    }

    public void invalidateOther(UUID playerId) {
        // don't remove immediately, wait for async thread to finish processing
        // and then remove it to prevent the player from being added back again
        synchronized (this.toRemove) {
            this.toRemove.add(playerId);
        }
    }

    @Override
    public boolean equals(Object obj) {
        if (this == obj) {
            return true;
        }
        if (!(obj instanceof CullPlayer other)) {
            return false;
        }
        return Objects.equals(this.player, other.player);
    }

    @Override
    public int hashCode() {
        return Objects.hash(this.player);
    }

    public void setSpectating(boolean spectating) {
        this.spectating = spectating;
    }
}
