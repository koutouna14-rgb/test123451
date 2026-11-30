package de.pianoman911.playerculling.core.freecam;

/**
 * Base Finder reveal, driven by the occlusion system of the player culling instead of a connected-air flood fill.
 * <p>
 * A breadth first flood starts in the cell of the player and only expands into open cells which the occlusion
 * raycaster reports as visible from one of the cameras (first person and both third person cameras). The cells
 * it collects are what the client may see for real, everything else of the hidden range stays masked.
 * Compared to "all air connected to the player" this reveals only what has a line of sight: a cave system behind
 * a corner, or a tunnel that is only connected through a long detour, stays masked.
 * <p>
 * Pure logic, no platform classes: the world is answered through {@link Sight}, which is backed by the
 * occlusion chunk cache and the faced occlusion raycaster on the cull threads (see {@code BaseFinderCuller}).
 * Fail closed: cells whose chunk data is unknown are reported closed by the {@link Sight} and never revealed.
 */
public final class OcclusionReveal {

    /** What the flood needs to know about the world. Cell coordinates are block coordinates. */
    public interface Sight {

        /**
         * @return true if the cell is not a fully opaque cube. Must return false for cells whose occlusion data is
         * not available (yet), they are treated as closed.
         */
        boolean isOpen(int x, int y, int z);

        /**
         * @return true if the cell can be seen from the first person camera or one of the third person cameras
         */
        boolean isVisible(int x, int y, int z);
    }

    /**
     * @param cells         visible open cells including the start cell
     * @param exhausted     the cell or the test budget ran out, the result is incomplete
     * @param tests         amount of {@link Sight#isVisible} calls
     */
    public record Result(PackedSet cells, boolean exhausted, int tests) {
    }

    private static final int[] DX = {1, -1, 0, 0, 0, 0};
    private static final int[] DY = {0, 0, 1, -1, 0, 0};
    private static final int[] DZ = {0, 0, 0, 0, 1, -1};

    private OcclusionReveal() {
    }

    /**
     * @param sx,sy,sz     cell of the player (always part of the result)
     * @param nearRadius   open cells within this distance of the start are taken without a visibility test
     * @param maxDistance  max distance from the start per axis
     * @param maxCells     budget of accepted cells
     * @param maxTests     budget of visibility tests (each one is up to three raycasts)
     * @param minY,maxY    inclusive Y range of cells which are looked at (the hidden range + margin)
     */
    public static Result visibleCells(int sx, int sy, int sz, int nearRadius, int maxDistance, int maxCells,
                                      int maxTests, int minY, int maxY, Sight sight) {
        PackedSet accepted = new PackedSet(Math.min(Math.max(maxCells, 16), 4096));
        PackedSet tested = new PackedSet(Math.min(Math.max(maxTests, 16), 8192));
        int[] queue = new int[3 * Math.min(Math.max(maxCells + 1, 16), 1024)];
        int head = 0, tail = 0;
        long startKey = RevealField.pack(sx, sy, sz);
        accepted.add(startKey);
        tested.add(startKey);
        queue[0] = sx;
        queue[1] = sy;
        queue[2] = sz;
        tail = 1;

        long nearSq = (long) nearRadius * nearRadius;
        boolean exhausted = false;
        int tests = 0;
        search:
        while (head < tail) {
            int cx = queue[head * 3], cy = queue[head * 3 + 1], cz = queue[head * 3 + 2];
            head++;
            for (int d = 0; d < 6; d++) {
                int x = cx + DX[d], y = cy + DY[d], z = cz + DZ[d];
                if (y < minY || y > maxY
                        || Math.abs(x - sx) > maxDistance || Math.abs(y - sy) > maxDistance
                        || Math.abs(z - sz) > maxDistance) {
                    continue;
                }
                if (!tested.add(RevealField.pack(x, y, z))) {
                    continue; // looked at already, from another cell
                }
                if (!sight.isOpen(x, y, z)) {
                    continue; // solid or unknown: the wall that stops the sight
                }
                long dx = x - sx, dy = y - sy, dz = z - sz;
                boolean visible = dx * dx + dy * dy + dz * dz <= nearSq;
                if (!visible) {
                    if (tests >= maxTests) {
                        exhausted = true;
                        break search;
                    }
                    tests++;
                    visible = sight.isVisible(x, y, z);
                }
                if (!visible) {
                    continue;
                }
                if (accepted.size() >= maxCells) {
                    exhausted = true;
                    break search;
                }
                accepted.add(RevealField.pack(x, y, z));
                if (tail * 3 + 3 > queue.length) {
                    queue = java.util.Arrays.copyOf(queue, queue.length * 2);
                }
                queue[tail * 3] = x;
                queue[tail * 3 + 1] = y;
                queue[tail * 3 + 2] = z;
                tail++;
            }
        }
        return new Result(accepted, exhausted, tests);
    }
}
