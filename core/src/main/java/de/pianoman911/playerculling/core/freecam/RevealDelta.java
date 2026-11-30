package de.pianoman911.playerculling.core.freecam;

import java.util.HashMap;
import java.util.Map;

/**
 * Bookkeeping around {@link OcclusionReveal}, used by one player on its cull thread only (not thread safe).
 * <ul>
 *   <li>{@link #withGrace}: hysteresis, a cell stays revealed until it was invisible for {@code hideDelay}
 *   passes in a row, becoming visible again is immediate (same rule as {@code culling.blocks.hide-delay-cycles})</li>
 *   <li>{@link #chunksToResend}: which chunks the client has to get again when the view changed</li>
 * </ul>
 */
public final class RevealDelta {

    /** cell -> passes in a row it was not visible, only for cells which are in their grace period */
    private final Map<Long, Integer> fading = new HashMap<>();

    /**
     * @param visible   cells visible in this pass, extended in place with the cells that are still in grace
     * @param previous  the result of the previous pass (including its grace cells), may be null
     * @return {@code visible}
     */
    public PackedSet withGrace(PackedSet visible, PackedSet previous, int hideDelay) {
        if (hideDelay <= 1 || previous == null) {
            this.fading.clear();
            return visible;
        }
        this.fading.keySet().removeIf(visible::contains); // seen again: the countdown starts over
        previous.forEachLong(key -> {
            if (visible.contains(key)) {
                return;
            }
            int missed = this.fading.merge(key, 1, Integer::sum);
            if (missed < hideDelay) {
                visible.add(key);
            } else {
                this.fading.remove(key);
            }
        });
        return visible;
    }

    public void clear() {
        this.fading.clear();
    }

    /** The protection switched on/off or the faked terrain changed: all chunks around the player are affected. */
    public static boolean needsFullResend(FreecamView old, FreecamView next) {
        return old.active != next.active || old.terrainFloorY != next.terrainFloorY;
    }

    public static long chunkKey(int chunkX, int chunkZ) {
        return ((long) chunkX << 32) | (chunkZ & 0xFFFFFFFFL);
    }

    /**
     * Chunks whose content differs between two views of the same world with the same on/off state and terrain
     * floor. When {@code active} or the terrain floor changed, everything around the player has to be sent again
     * instead (see {@link #needsFullResend}).
     *
     * @return chunk keys ({@link #chunkKey}), empty if the views are equivalent
     */
    public static PackedSet chunksOfChange(FreecamView old, FreecamView next, int ceilingY) {
        PackedSet chunks = new PackedSet();
        if (!next.active) {
            return chunks; // nothing is hidden, nothing to change
        }
        // only chunks where something changed: symmetric difference of the revealed blocks
        if (next.reveal instanceof PackedSet nextSet && old.reveal instanceof PackedSet oldSet) {
            nextSet.forEachLong(key -> {
                if (!oldSet.contains(key)) {
                    chunks.add(chunkKey(RevealField.unpackX(key) >> 4, RevealField.unpackZ(key) >> 4));
                }
            });
            oldSet.forEachLong(key -> {
                if (!nextSet.contains(key)) {
                    chunks.add(chunkKey(RevealField.unpackX(key) >> 4, RevealField.unpackZ(key) >> 4));
                }
            });
        } else {
            for (long key : next.reveal) {
                if (!old.reveal.contains(key)) {
                    chunks.add(chunkKey(RevealField.unpackX(key) >> 4, RevealField.unpackZ(key) >> 4));
                }
            }
            for (long key : old.reveal) {
                if (!next.reveal.contains(key)) {
                    chunks.add(chunkKey(RevealField.unpackX(key) >> 4, RevealField.unpackZ(key) >> 4));
                }
            }
        }
        // the sphere around the player only matters where it can reach the hidden range
        int r = next.nearRadius;
        if ((old.py - r <= ceilingY || next.py - r <= ceilingY)
                && (old.px != next.px || old.py != next.py || old.pz != next.pz)) {
            for (FreecamView v : new FreecamView[]{old, next}) {
                for (int cx = (v.px - r) >> 4; cx <= (v.px + r) >> 4; cx++) {
                    for (int cz = (v.pz - r) >> 4; cz <= (v.pz + r) >> 4; cz++) {
                        chunks.add(chunkKey(cx, cz));
                    }
                }
            }
        }
        return chunks;
    }
}
