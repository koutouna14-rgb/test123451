package de.pianoman911.playerculling.platformcommon.platform.world;

import de.pianoman911.playerculling.platformcommon.cache.OcclusionWorldCache;
import de.pianoman911.playerculling.platformcommon.platform.IPlatform;
import de.pianoman911.playerculling.platformcommon.platform.entity.PlatformEntity;
import de.pianoman911.playerculling.platformcommon.platform.entity.PlatformPlayer;
import de.pianoman911.playerculling.platformcommon.util.BlockPosLong;
import de.pianoman911.playerculling.platformcommon.util.TickRefreshSupplier;
import de.pianoman911.playerculling.platformcommon.vector.Vec3d;
import de.pianoman911.playerculling.platformcommon.vector.Vec3i;
import net.kyori.adventure.key.Key;
import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;

import java.awt.Color;
import java.util.Collection;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

@NullMarked
public abstract class PlatformWorld {

    protected final OcclusionWorldCache cache = new OcclusionWorldCache(this);
    protected final TickRefreshSupplier<List<PlatformPlayer>> playersInWorld;
    // non-player entities (e.g. villagers) which take part in culling, maintained by the platform implementation
    private final Map<UUID, PlatformEntity> cullableEntities = new ConcurrentHashMap<>();
    // blocks (chests, crafting tables, ...) which take part in block culling, grouped by chunk key
    // (see BlockPosLong#chunkKey), the values are packed block positions (see BlockPosLong#pack)
    private final Map<Long, Set<Long>> cullableBlocks = new ConcurrentHashMap<>();
    // cached open side masks of the cullable blocks (bit i = neighbour in FACES order i is open, see OPEN_MASK_VALID),
    // absent = not computed yet. Invalidated when the terrain around a block changes.
    private final Map<Long, Byte> openMasks = new ConcurrentHashMap<>();
    // bumped on every change of the block index or of the occlusion terrain, lets viewers detect "something changed"
    private final AtomicInteger blockCullVersion = new AtomicInteger();
    public static final byte OPEN_MASK_VALID = 0x40;
    private static final int[][] NEIGHBOURS = {{1, 0, 0}, {-1, 0, 0}, {0, 1, 0}, {0, -1, 0}, {0, 0, 1}, {0, 0, -1}};

    public PlatformWorld(IPlatform platform) {
        this.playersInWorld = new TickRefreshSupplier<>(platform, this::getPlayers0);
    }

    public OcclusionWorldCache getOcclusionWorldCache() {
        return this.cache;
    }

    @Nullable
    public abstract PlatformChunkAccess getChunkAccess(int x, int z);

    public abstract String getName();

    /** Stable unique id of the world, used to tag Base Finder views. */
    public abstract java.util.UUID getWorldId();

    public abstract Key getKey();

    /**
     * Generated structures which intersect a LOADED chunk (never loads one). Used by the structures command to
     * compare real bounding boxes with ceiling-y. Main thread only. Platforms without the information keep the default.
     */
    public java.util.List<PlatformStructure> getStructures(int chunkX, int chunkZ) {
        return java.util.List.of();
    }

    /**
     * Terrain Protection (the faked surface above a player sealed in a cave) only exists for the Overworld.
     * Has to be a plain field read: the cull threads call it. Platforms keep the default if they have no Overworld.
     */
    public boolean isOverworld() {
        return false;
    }

    // Exclusive
    public abstract int getMinY();

    // Exclusive
    public abstract int getMaxY();

    public abstract int getTrackingDistance();

    public abstract int getTrackingDistance(PlatformPlayer player);

    public List<PlatformPlayer> getPlayers() {
        return this.playersInWorld.get();
    }

    public int getPlayerCount() {
        return this.playersInWorld.get().size();
    }

    protected abstract List<PlatformPlayer> getPlayers0();

    public void addCullableEntity(PlatformEntity entity) {
        this.cullableEntities.put(entity.getUniqueId(), entity);
    }

    public void removeCullableEntity(UUID entityId) {
        this.cullableEntities.remove(entityId);
    }

    public void clearCullableEntities() {
        this.cullableEntities.clear();
    }

    /**
     * @return a live, thread-safe view of the non-player entities which should be culled
     */
    public Collection<PlatformEntity> getCullableEntities() {
        return Collections.unmodifiableCollection(this.cullableEntities.values());
    }

    public boolean hasCullableBlocks() {
        return !this.cullableBlocks.isEmpty();
    }

    public void addCullableBlock(int x, int y, int z) {
        long packed = BlockPosLong.pack(x, y, z);
        this.cullableBlocks.computeIfAbsent(BlockPosLong.chunkKeyOfBlock(x, z), key -> ConcurrentHashMap.newKeySet())
                .add(packed);
        this.openMasks.remove(packed);
        this.blockCullVersion.incrementAndGet();
    }

    public void removeCullableBlock(int x, int y, int z) {
        long chunkKey = BlockPosLong.chunkKeyOfBlock(x, z);
        long packed = BlockPosLong.pack(x, y, z);
        this.cullableBlocks.computeIfPresent(chunkKey, (key, blocks) -> {
            blocks.remove(packed);
            return blocks.isEmpty() ? null : blocks;
        });
        this.openMasks.remove(packed);
        this.blockCullVersion.incrementAndGet();
    }

    /**
     * Replaces all cullable blocks of a chunk.
     */
    public void setChunkCullableBlocks(int chunkX, int chunkZ, long[] packedPositions) {
        long chunkKey = BlockPosLong.chunkKey(chunkX, chunkZ);
        this.dropMasksOfChunk(chunkX, chunkZ);
        this.blockCullVersion.incrementAndGet();
        if (packedPositions.length == 0) {
            this.cullableBlocks.remove(chunkKey);
            return;
        }
        Set<Long> blocks = ConcurrentHashMap.newKeySet(packedPositions.length);
        for (long packed : packedPositions) {
            blocks.add(packed);
        }
        this.cullableBlocks.put(chunkKey, blocks);
    }

    public void removeChunkCullableBlocks(int chunkX, int chunkZ) {
        this.dropMasksOfChunk(chunkX, chunkZ);
        this.cullableBlocks.remove(BlockPosLong.chunkKey(chunkX, chunkZ));
        this.blockCullVersion.incrementAndGet();
    }

    public void clearCullableBlocks() {
        this.cullableBlocks.clear();
        this.openMasks.clear();
        this.blockCullVersion.incrementAndGet();
    }

    private void dropMasksOfChunk(int chunkX, int chunkZ) {
        Set<Long> blocks = this.cullableBlocks.get(BlockPosLong.chunkKey(chunkX, chunkZ));
        if (blocks != null) {
            for (long packed : blocks) {
                this.openMasks.remove(packed);
            }
        }
    }

    /**
     * @return a counter which changes whenever the block index or the occlusion terrain changed
     */
    public int getBlockCullVersion() {
        return this.blockCullVersion.get();
    }

    /**
     * @return the cached open side mask (with {@link #OPEN_MASK_VALID} set), or 0 if not cached
     */
    public int getOpenMask(long packed) {
        Byte mask = this.openMasks.get(packed);
        return mask == null ? 0 : mask;
    }

    public void putOpenMask(long packed, int mask) {
        this.openMasks.put(packed, (byte) (mask | OPEN_MASK_VALID));
    }

    /**
     * Called when the occlusion data of one block changed: the open masks of its neighbours are outdated.
     */
    public void onTerrainChanged(int x, int y, int z) {
        for (int[] face : NEIGHBOURS) {
            this.openMasks.remove(BlockPosLong.pack(x + face[0], y + face[1], z + face[2]));
        }
        this.openMasks.remove(BlockPosLong.pack(x, y, z));
        this.blockCullVersion.incrementAndGet();
    }

    /**
     * Called when the occlusion data of a whole chunk became available: masks computed before may have
     * seen it as empty, this also affects the border blocks of the neighbour chunks.
     */
    public void onChunkTerrainLoaded(int chunkX, int chunkZ) {
        for (int dx = -1; dx <= 1; dx++) {
            for (int dz = -1; dz <= 1; dz++) {
                if (dx == 0 || dz == 0) { // the chunk itself and its 4 direct neighbours
                    this.dropMasksOfChunk(chunkX + dx, chunkZ + dz);
                }
            }
        }
        this.blockCullVersion.incrementAndGet();
    }

    /**
     * @return a live, thread-safe set with the packed positions of the cullable blocks in a chunk, or null if none
     */
    @Nullable
    public Set<Long> getCullableBlocks(int chunkX, int chunkZ) {
        return this.cullableBlocks.get(BlockPosLong.chunkKey(chunkX, chunkZ));
    }

    @Nullable
    public abstract Vec3d rayTraceBlocks(Vec3d start, Vec3d dir, double maxDistance);

    public abstract void spawnColoredParticle(double x, double y, double z, Color color, float size);

    public void spawnColoredParticle(Vec3d pos, Color color, float size) {
        this.spawnColoredParticle(pos.getX(), pos.getY(), pos.getZ(), color, size);
    }

    public abstract String getBlockStateStringOfBlock(Vec3i blockPos);
}
