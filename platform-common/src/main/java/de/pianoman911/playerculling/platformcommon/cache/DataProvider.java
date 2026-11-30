package de.pianoman911.playerculling.platformcommon.cache;


import de.pianoman911.playerculling.platformcommon.platform.world.PlatformWorld;

public interface DataProvider {

    void world(PlatformWorld world);

    boolean isOpaqueFullCube(int x, int y, int z);

    int getPlayerViewDistance();

    /**
     * Base Finder: whether the occlusion data of the chunk with this block position is fully available. Cells of
     * chunks which are not ready are treated as closed (fail closed), they are never revealed.
     * Providers which always have all data can keep the default.
     */
    default boolean isChunkComputed(int blockX, int blockZ) {
        return true;
    }
}
