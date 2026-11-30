package de.pianoman911.playerculling.core.freecam;

import java.util.ArrayList;
import java.util.BitSet;
import java.util.List;

/**
 * Removes the light of fully masked sections, so the light data does not show where caves were.
 * Light has one extra section below the world: light index = section index + 1.
 */
public final class LightMasker {

    private LightMasker() {
    }

    /**
     * @param yMask  sections which have an array
     * @param empty  sections known to be all zero
     * @param arrays arrays for the set bits of yMask, in order
     * @return the new arrays list, masks are edited in place
     */
    public static List<byte[]> mask(BitSet yMask, BitSet empty, List<byte[]> arrays, boolean[] maskedSections) {
        List<byte[]> out = new ArrayList<>(arrays.size());
        int arrayIdx = 0;
        for (int bit = yMask.nextSetBit(0); bit >= 0; bit = yMask.nextSetBit(bit + 1)) {
            byte[] arr = arrays.get(arrayIdx++);
            int section = bit - 1;
            if (section >= 0 && section < maskedSections.length && maskedSections[section]) {
                yMask.clear(bit);
                empty.set(bit);
            } else {
                out.add(arr);
            }
        }
        for (int s = 0; s < maskedSections.length; s++) {
            if (maskedSections[s]) {
                empty.set(s + 1);
            }
        }
        return out;
    }
}
