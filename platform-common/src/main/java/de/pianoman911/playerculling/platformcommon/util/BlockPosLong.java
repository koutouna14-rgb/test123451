package de.pianoman911.playerculling.platformcommon.util;

/**
 * Packs block positions into a long, same layout as vanilla's {@code BlockPos#asLong}.
 */
public final class BlockPosLong {

    private static final int PACKED_X_LENGTH = 26;
    private static final int PACKED_Z_LENGTH = 26;
    private static final int PACKED_Y_LENGTH = 12;
    private static final long PACKED_X_MASK = (1L << PACKED_X_LENGTH) - 1L;
    private static final long PACKED_Y_MASK = (1L << PACKED_Y_LENGTH) - 1L;
    private static final long PACKED_Z_MASK = (1L << PACKED_Z_LENGTH) - 1L;
    private static final int Z_OFFSET = PACKED_Y_LENGTH;
    private static final int X_OFFSET = PACKED_Y_LENGTH + PACKED_Z_LENGTH;

    private BlockPosLong() {
    }

    public static long pack(int x, int y, int z) {
        return (x & PACKED_X_MASK) << X_OFFSET | (y & PACKED_Y_MASK) | (z & PACKED_Z_MASK) << Z_OFFSET;
    }

    public static int x(long packed) {
        return (int) (packed << (64 - X_OFFSET - PACKED_X_LENGTH) >> (64 - PACKED_X_LENGTH));
    }

    public static int y(long packed) {
        return (int) (packed << (64 - PACKED_Y_LENGTH) >> (64 - PACKED_Y_LENGTH));
    }

    public static int z(long packed) {
        return (int) (packed << (64 - Z_OFFSET - PACKED_Z_LENGTH) >> (64 - PACKED_Z_LENGTH));
    }

    public static long chunkKey(int chunkX, int chunkZ) {
        return (long) chunkZ << 32 | (chunkX & 0xFFFFFFFFL);
    }

    public static long chunkKeyOfBlock(int x, int z) {
        return chunkKey(x >> 4, z >> 4);
    }
}
