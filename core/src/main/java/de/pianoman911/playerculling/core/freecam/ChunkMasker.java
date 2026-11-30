package de.pianoman911.playerculling.core.freecam;

import java.util.Arrays;

/**
 * Pure chunk masking: replaces everything in the hidden range of a chunk by camouflage (smart fill) or air.
 * Sections are int[4096] of global block state ids, index y * 256 + z * 16 + x, null = all air.
 * <p>
 * Performance notes (the results are identical to the first, HashMap based version, see the differential
 * test in {@code freecam-selftest-optim.java.txt}): no boxing in the fill selection, column scans walk layer by
 * layer (sequential memory), constant layers are written without per block work.
 */
public final class ChunkMasker {

    /** Which blocks stay real. */
    public interface Reveal {
        Reveal NONE = (x, y, z) -> false;

        /** @param x,z chunk local, y world */
        boolean isRevealed(int x, int y, int z);
    }

    /** column index (z * 16 + x) -> index of the 4x4 cell column inside a section's 64 cells */
    private static final int[] COL_CELL = new int[256];

    static {
        for (int col = 0; col < 256; col++) {
            int x = col & 15, z = col >> 4;
            COL_CELL[col] = (x >> 2) | ((z >> 2) << 4);
        }
    }

    private final BlockClassifier cls;
    private final FreecamParams params;

    public ChunkMasker(BlockClassifier cls, FreecamParams params) {
        this.cls = cls;
        this.params = params;
    }

    /** Result of {@link #mask}: which sections were fully replaced (for the light) and whether anything changed. */
    public record Result(boolean changed, boolean[] fullyMasked) {
    }

    /**
     * @param hideFrom lowest hidden Y, usually the world min
     * @param hideTo   highest hidden Y (inclusive), usually ceilingY
     */
    public Result mask(int[][] sections, int minY, int hideFrom, int hideTo, Reveal reveal) {
        boolean[] full = new boolean[sections.length];
        int top = minY + sections.length * 16 - 1;
        hideFrom = Math.max(hideFrom, minY);
        hideTo = Math.min(hideTo, top);
        if (hideTo < hideFrom) {
            return new Result(false, full);
        }
        int[] topSolid = topSolid(sections, minY);
        int maxTop = Integer.MIN_VALUE;
        for (int v : topSolid) if (v > maxTop) maxTop = v;
        Fill fill = this.params.smartFill() ? this.buildFill(sections) : null;
        boolean noReveal = reveal == Reveal.NONE;
        boolean changed = false;
        int airId = this.cls.airId();
        for (int s = 0; s < sections.length; s++) {
            int secMin = minY + s * 16;
            int lo = Math.max(hideFrom, secMin), hi = Math.min(hideTo, secMin + 15);
            if (hi < lo) continue;
            int[] sec = sections[s];
            boolean anyKept = false;
            for (int y = lo; y <= hi; y++) {
                if (y > maxTop) {
                    anyKept = true; // open to the sky in every column: stays real (the reveal is never asked)
                    continue;
                }
                int ly = y - secMin;
                int base = ly << 8;
                int cellRow = s * 64 + ((ly >> 2) << 2);
                for (int col = 0; col < 256; col++) {
                    if (y > topSolid[col] || (!noReveal && reveal.isRevealed(col & 15, y, col >> 4))) {
                        anyKept = true; // open to the sky or revealed: stays real
                        continue;
                    }
                    int nid;
                    if (fill != null) {
                        int id = fill.cellId[cellRow + COL_CELL[col]];
                        nid = id >= 0 ? id : fill.fallback;
                    } else {
                        nid = airId;
                    }
                    if (sec == null) {
                        if (nid == airId) continue;
                        sec = sections[s] = new int[4096];
                        Arrays.fill(sec, airId);
                    }
                    int idx = base | col;
                    if (sec[idx] != nid) {
                        sec[idx] = nid;
                        changed = true;
                    }
                }
            }
            full[s] = !anyKept && lo == secMin && hi == secMin + 15;
        }
        return new Result(changed, full);
    }

    /**
     * Terrain protection: everything above {@code floorY} is replaced by a fake surface: stone up to a single
     * height for the whole chunk, topped by the most common surface block.
     */
    public boolean fakeTerrain(int[][] sections, int minY, int floorY) {
        int top = minY + sections.length * 16 - 1;
        if (floorY >= top) return false;
        int[] topSolid = topSolid(sections, minY);
        long sum = 0;
        int n = 0;
        for (int v : topSolid) {
            if (v >= minY) { sum += v; n++; }
        }
        int fakeTop = n == 0 ? floorY : (int) Math.max(floorY, sum / n);
        int rock = this.params.fallbackId();
        int surface = rock;
        Fill fill = this.params.smartFill() ? this.buildFill(sections) : null;
        // surface block: most common fillable block directly under the roofs.
        // (kept as a HashMap on purpose: with equal counts the winner depends on its iteration order)
        java.util.HashMap<Integer, Integer> freq = new java.util.HashMap<>();
        for (int col = 0; col < 256; col++) {
            int ty = topSolid[col];
            if (ty < minY) continue;
            int s = (ty - minY) >> 4;
            int[] sec = sections[s];
            if (sec == null) continue;
            int id = sec[((ty - minY) & 15) << 8 | col];
            if (this.cls.isFillable(id)) freq.merge(id, 1, Integer::sum);
        }
        int best = 0;
        for (var e : freq.entrySet()) if (e.getValue() > best) { best = e.getValue(); surface = e.getKey(); }
        boolean changed = false;
        int airId = this.cls.airId();
        for (int s = 0; s < sections.length; s++) {
            int secMin = minY + s * 16;
            if (secMin + 15 <= floorY) continue;
            int[] sec = sections[s];
            for (int ly = 0; ly < 16; ly++) {
                int y = secMin + ly;
                if (y <= floorY) continue;
                int base = ly << 8;
                if (y < fakeTop && fill != null) {
                    // per block fill from the cell map
                    int cellRow = s * 64 + ((ly >> 2) << 2);
                    for (int col = 0; col < 256; col++) {
                        int id = fill.cellId[cellRow + COL_CELL[col]];
                        int v = id >= 0 ? id : fill.fallback;
                        if (sec == null) {
                            if (v == airId) continue;
                            sec = sections[s] = new int[4096];
                            Arrays.fill(sec, airId);
                        }
                        if (sec[base | col] != v) { sec[base | col] = v; changed = true; }
                    }
                } else {
                    int v = y < fakeTop ? rock : (y == fakeTop ? surface : airId);
                    if (sec == null) {
                        if (v == airId) continue;
                        sec = sections[s] = new int[4096];
                        Arrays.fill(sec, airId);
                    }
                    for (int col = 0; col < 256; col++) {
                        if (sec[base | col] != v) { sec[base | col] = v; changed = true; }
                    }
                }
            }
        }
        return changed;
    }

    /** Highest roofing block per column (world Y), minY - 1 if none. Index z * 16 + x. */
    public int[] topSolid(int[][] sections, int minY) {
        int[] out = new int[256];
        Arrays.fill(out, minY - 1);
        int remaining = 256;
        int lastId = -1;
        boolean lastNonRoof = false;
        // layer by layer from the top: sequential reads, every column stops at its first roofing block
        for (int s = sections.length - 1; s >= 0; s--) {
            int[] sec = sections[s];
            if (sec == null) continue;
            for (int ly = 15; ly >= 0; ly--) {
                int base = ly << 8;
                int y = minY + s * 16 + ly;
                for (int col = 0; col < 256; col++) {
                    if (out[col] >= minY) continue; // already resolved (a found Y is always >= minY)
                    int id = sec[base | col];
                    if (id != lastId) {
                        lastId = id;
                        lastNonRoof = this.cls.isNonRoof(id);
                    }
                    if (!lastNonRoof) {
                        out[col] = y;
                        if (--remaining == 0) return out;
                    }
                }
            }
        }
        return out;
    }

    // ── fill selection ───────────────────────────────────────────────────

    /**
     * Per 4x4x4 cell the most common fillable rock (ties: the lowest id); empty cells grow from their
     * neighbours. Counts live in small primitive arrays, a cell has at most 64 different ids.
     */
    private Fill buildFill(int[][] sections) {
        int sectionCount = sections.length;
        int cells = sectionCount * 64;
        int[] cellId = new int[cells];
        int[] cellCount = new int[cells];
        Arrays.fill(cellId, -1);
        int[] bandIds = new int[64];
        int[] bandCnt = new int[64];
        int bandN = 0;
        int[] ids = new int[64];
        int[] cnt = new int[64];
        int lastId = -1;
        boolean lastFillable = false;
        for (int s = 0; s < sectionCount; s++) {
            int[] sec = sections[s];
            if (sec == null) continue;
            for (int c = 0; c < 64; c++) {
                int bx = (c & 3) << 2, by = ((c >> 2) & 3) << 2, bz = ((c >> 4) & 3) << 2;
                int n = 0;
                for (int ly = by; ly < by + 4; ly++)
                    for (int z = bz; z < bz + 4; z++) {
                        int row = ly << 8 | z << 4;
                        for (int x = bx; x < bx + 4; x++) {
                            int id = sec[row | x];
                            if (id != lastId) {
                                lastId = id;
                                lastFillable = this.cls.isFillable(id);
                            }
                            if (!lastFillable) continue;
                            int k = 0;
                            while (k < n && ids[k] != id) k++;
                            if (k == n) {
                                ids[n] = id;
                                cnt[n] = 1;
                                n++;
                            } else {
                                cnt[k]++;
                            }
                        }
                    }
                int bestId = -1, bestN = 0;
                for (int k = 0; k < n; k++) {
                    int cn = cnt[k];
                    if (cn > bestN || (cn == bestN && ids[k] < bestId)) { bestN = cn; bestId = ids[k]; }
                    int b = 0;
                    while (b < bandN && bandIds[b] != ids[k]) b++;
                    if (b == bandN) {
                        if (bandN == bandIds.length) {
                            bandIds = Arrays.copyOf(bandIds, bandN * 2);
                            bandCnt = Arrays.copyOf(bandCnt, bandN * 2);
                        }
                        bandIds[bandN] = ids[k];
                        bandCnt[bandN] = cn;
                        bandN++;
                    } else {
                        bandCnt[b] += cn;
                    }
                }
                if (bestId >= 0) { cellId[s * 64 + c] = bestId; cellCount[s * 64 + c] = bestN; }
            }
        }
        int[] nbIds = new int[26];
        int[] nbCnt = new int[26];
        for (int round = 0; round < 8; round++) {
            int[] next = cellId.clone();
            boolean changed = false;
            for (int i = 0; i < cells; i++) {
                if (cellId[i] != -1) continue;
                int s = i >> 6, c = i & 63;
                int cx = c & 3, cy = ((c >> 2) & 3) + s * 4, cz = (c >> 4) & 3;
                int m = 0;
                for (int dx = -1; dx <= 1; dx++) for (int dy = -1; dy <= 1; dy++) for (int dz = -1; dz <= 1; dz++) {
                    int nx = cx + dx, ny = cy + dy, nz = cz + dz;
                    if ((dx | dy | dz) == 0 || nx < 0 || nx > 3 || nz < 0 || nz > 3 || ny < 0 || ny >= sectionCount * 4) continue;
                    int nIdx = (ny >> 2) * 64 + (nx | (ny & 3) << 2 | nz << 4);
                    if (cellId[nIdx] == -1) continue;
                    int w = Math.max(1, cellCount[nIdx]);
                    int k = 0;
                    while (k < m && nbIds[k] != cellId[nIdx]) k++;
                    if (k == m) { nbIds[m] = cellId[nIdx]; nbCnt[m] = w; m++; } else { nbCnt[k] += w; }
                }
                int bestId = -1, bestN = 0;
                for (int k = 0; k < m; k++) {
                    if (nbCnt[k] > bestN || (nbCnt[k] == bestN && nbIds[k] < bestId)) { bestN = nbCnt[k]; bestId = nbIds[k]; }
                }
                if (bestId != -1) { next[i] = bestId; changed = true; }
            }
            cellId = next;
            if (!changed) break;
        }
        int bandBest = this.params.fallbackId(), bn = 0;
        for (int b = 0; b < bandN; b++) {
            if (bandCnt[b] > bn || (bandCnt[b] == bn && bandIds[b] < bandBest)) { bn = bandCnt[b]; bandBest = bandIds[b]; }
        }
        return new Fill(cellId, bandBest);
    }

    private record Fill(int[] cellId, int fallback) {
    }
}
