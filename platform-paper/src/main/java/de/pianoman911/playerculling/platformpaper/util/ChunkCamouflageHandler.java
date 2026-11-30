package de.pianoman911.playerculling.platformpaper.util;

import org.bukkit.World;
import org.jspecify.annotations.NullMarked;

import java.util.UUID;

/**
 * Callbacks used by the chunk packet camouflage of a version specific {@link PaperNmsAdapter}.
 * All methods are called on the main thread while a chunk packet is built.
 */
@NullMarked
public interface ChunkCamouflageHandler {

    /**
     * @return whether the chunk packet for this player may contain camouflaged blocks
     */
    boolean shouldCamouflage(UUID playerId, World world);

    /**
     * @return blocks closer than this (in blocks) to the player are never camouflaged
     */
    int minHideDistance();

    /**
     * Called after the packet for a chunk was built and the given blocks were replaced by camouflage in it.
     * The same player gets a PlayerChunkLoadEvent for that chunk right after the packet was sent.
     *
     * @param packedPositions positions packed with BlockPosLong
     */
    void onChunkCamouflaged(UUID playerId, World world, int chunkX, int chunkZ, long[] packedPositions);
}
