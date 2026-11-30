package de.pianoman911.playerculling.core.freecam;

import java.util.Set;

/**
 * Connected-air flood fill used for the reveal (blocks which stay real around a player) and for the
 * "is there a way up" checks.
 * <p>
 * Allocation free hot loop: the visited set is a {@link PackedSet} (primitive longs) and the queue is a plain
 * int array. The visiting order (breadth first, directions +x -x +y -y +z -z) and therefore every result,
 * including which blocks make it in when the node budget runs out, is identical to the older HashSet based version.
 */
public final class RevealField {

    @FunctionalInterface
    public interface Passable {
        boolean test(int x, int y, int z);
    }

    /** Result of a flood fill. */
    public record Flood(Set<Long> air, int maxY, boolean exhausted, boolean reachedTarget) {
    }

    private static final int[] DX = {1, -1, 0, 0, 0, 0};
    private static final int[] DY = {0, 0, 1, -1, 0, 0};
    private static final int[] DZ = {0, 0, 0, 0, 1, -1};

    private RevealField() {
    }

    public static long pack(int x, int y, int z) {
        return ((long) (x & 0x3FFFFFF) << 38) | ((long) (z & 0x3FFFFFF) << 12) | (y & 0xFFF);
    }

    public static int unpackX(long key) {
        return (int) (key >> 38);
    }

    public static int unpackY(long key) {
        return (int) (key << 52 >> 52);
    }

    public static int unpackZ(long key) {
        return (int) (key << 26 >> 38);
    }

    /**
     * @param radius    max distance from the start per axis
     * @param maxNodes  node budget; exceeding it sets {@code exhausted}
     * @param targetY   stops early with reachedTarget when a block at this Y or higher is reached (Integer.MAX_VALUE = never)
     */
    public static Flood flood(int sx, int sy, int sz, int radius, int maxNodes, int targetY, Passable passable) {
        PackedSet seen = new PackedSet(Math.min(Math.max(maxNodes, 16), 4096));
        int[] queue = new int[3 * Math.min(Math.max(maxNodes + 1, 16), 1024)];
        int head = 0, tail = 0; // in nodes
        seen.add(pack(sx, sy, sz));
        queue[0] = sx;
        queue[1] = sy;
        queue[2] = sz;
        tail = 1;
        int maxY = sy;
        boolean exhausted = false;
        boolean reached = sy >= targetY;
        while (head < tail && !reached) {
            int cx = queue[head * 3], cy = queue[head * 3 + 1], cz = queue[head * 3 + 2];
            head++;
            for (int d = 0; d < 6; d++) {
                int x = cx + DX[d], y = cy + DY[d], z = cz + DZ[d];
                if (Math.abs(x - sx) > radius || Math.abs(z - sz) > radius || Math.abs(y - sy) > radius) continue;
                long key = pack(x, y, z);
                if (seen.contains(key) || !passable.test(x, y, z)) continue;
                if (seen.size() >= maxNodes) {
                    exhausted = true;
                    head = tail; // like queue.clear()
                    break;
                }
                seen.add(key);
                if (tail * 3 + 3 > queue.length) {
                    queue = java.util.Arrays.copyOf(queue, queue.length * 2);
                }
                queue[tail * 3] = x;
                queue[tail * 3 + 1] = y;
                queue[tail * 3 + 2] = z;
                tail++;
                if (y > maxY) maxY = y;
                if (y >= targetY) {
                    reached = true;
                    break;
                }
            }
        }
        return new Flood(seen, maxY, exhausted, reached);
    }

    /**
     * Adds a shell of {@code shell} blocks (steps in the 6 directions) around the air blocks, so walls and the
     * floor stay real too. Only the newest layer is expanded each round, which keeps it cheap.
     */
    public static Set<Long> withShell(Set<Long> air, int shell) {
        PackedSet out = new PackedSet(Math.max(16, air.size() * 3));
        LongBuf first = new LongBuf(air.size());
        if (air instanceof PackedSet packed) {
            packed.forEachLong(k -> {
                out.add(k);
                first.add(k);
            });
        } else {
            for (long k : air) {
                out.add(k);
                first.add(k);
            }
        }
        LongBuf frontier = first;
        for (int round = 0; round < shell; round++) {
            LongBuf next = new LongBuf(frontier.size * 2);
            for (int i = 0; i < frontier.size; i++) {
                long key = frontier.data[i];
                int x = unpackX(key), y = unpackY(key), z = unpackZ(key);
                for (int d = 0; d < 6; d++) {
                    long n = pack(x + DX[d], y + DY[d], z + DZ[d]);
                    if (out.add(n)) next.add(n);
                }
            }
            frontier = next;
        }
        return out;
    }

    /** Minimal growable long array. */
    private static final class LongBuf {
        long[] data;
        int size;

        LongBuf(int expected) {
            this.data = new long[Math.max(16, expected)];
        }

        void add(long v) {
            if (this.size == this.data.length) this.data = java.util.Arrays.copyOf(this.data, this.size * 2);
            this.data[this.size++] = v;
        }
    }
}
