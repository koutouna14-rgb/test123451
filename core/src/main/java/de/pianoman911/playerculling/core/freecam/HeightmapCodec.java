package de.pianoman911.playerculling.core.freecam;

/** Packs per column heights the way the chunk packet does (entries do not span longs). */
public final class HeightmapCodec {

    private HeightmapCodec() {
    }

    public static int bitsFor(int worldHeight) {
        return 32 - Integer.numberOfLeadingZeros(worldHeight); // ceillog2(height + 1)
    }

    /** @param heights 256 values, index z * 16 + x, 0 = empty column, else (topY - minY + 1) */
    public static long[] pack(int[] heights, int worldHeight) {
        int bits = bitsFor(worldHeight);
        int perLong = 64 / bits;
        long[] out = new long[(256 + perLong - 1) / perLong];
        long mask = (1L << bits) - 1;
        for (int i = 0; i < 256; i++) {
            int l = i / perLong;
            int shift = (i % perLong) * bits;
            out[l] |= ((long) heights[i] & mask) << shift;
        }
        return out;
    }

    public static int[] unpack(long[] data, int worldHeight) {
        int bits = bitsFor(worldHeight);
        int perLong = 64 / bits;
        long mask = (1L << bits) - 1;
        int[] out = new int[256];
        for (int i = 0; i < 256; i++) {
            out[i] = (int) ((data[i / perLong] >>> ((i % perLong) * bits)) & mask);
        }
        return out;
    }

    /** Heights of the first non-air block from the top; sections[i] is int[4096] (y*256+z*16+x) or null. */
    public static int[] compute(int[][] sections, BlockClassifier cls, boolean motionBlocking) {
        int[] out = new int[256];
        int remaining = 256;
        int lastId = -1;
        boolean lastAir = false;
        // layer by layer from the top (sequential reads); every column stops at its first non-air block
        for (int s = sections.length - 1; s >= 0; s--) {
            int[] sec = sections[s];
            if (sec == null) continue;
            for (int ly = 15; ly >= 0; ly--) {
                int base = ly << 8;
                int h = s * 16 + ly + 1;
                for (int col = 0; col < 256; col++) {
                    if (out[col] != 0) continue;
                    int id = sec[base | col];
                    if (id != lastId) {
                        lastId = id;
                        lastAir = cls.isAir(id);
                    }
                    if (!lastAir) {
                        out[col] = h;
                        if (--remaining == 0) return out;
                    }
                }
            }
        }
        return out;
    }
}
