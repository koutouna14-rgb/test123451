package de.pianoman911.playerculling.core.freecam;

import java.util.Set;
import java.util.UUID;

/**
 * Immutable snapshot of what a player may see. Written by the cull thread of the player (or, as a fail-closed
 * bootstrap, by the main thread), read by the network threads.
 */
public final class FreecamView {

    public static final int NO_TERRAIN = Integer.MIN_VALUE;

    public final UUID worldId;
    /** Hidden range protection is active. */
    public final boolean active;
    public final int px, py, pz;
    public final int nearRadius;
    /** Connected air plus shell, packed with {@link RevealField#pack}. */
    public final Set<Long> reveal;
    /** Terrain protection: everything above this Y is fake, {@link #NO_TERRAIN} = off. */
    public final int terrainFloorY;

    /** Same set as {@link #reveal} when it is a {@link PackedSet}: lookups without boxing. */
    private final PackedSet packedReveal;
    private final int nearRadiusSq;

    public FreecamView(UUID worldId, boolean active, int px, int py, int pz, int nearRadius,
                       Set<Long> reveal, int terrainFloorY) {
        this.worldId = worldId;
        this.active = active;
        this.px = px;
        this.py = py;
        this.pz = pz;
        this.nearRadius = nearRadius;
        this.reveal = reveal;
        this.terrainFloorY = terrainFloorY;
        this.packedReveal = reveal instanceof PackedSet packed ? packed : null;
        this.nearRadiusSq = nearRadius * nearRadius;
    }

    public boolean isRevealed(int x, int y, int z) {
        int dx = x - this.px, dy = y - this.py, dz = z - this.pz;
        if (dx * dx + dy * dy + dz * dz <= this.nearRadiusSq) {
            return true;
        }
        PackedSet packed = this.packedReveal;
        if (packed != null) {
            return packed.contains(RevealField.pack(x, y, z));
        }
        return !this.reveal.isEmpty() && this.reveal.contains(RevealField.pack(x, y, z));
    }

    /** Chunk column -> bit set of the sections (y >> 4) that contain revealed blocks. Open addressing, no boxing. */
    private static final class SectionBits {
        private long[] keys = new long[64];
        private long[] bits = new long[64]; // 0 = empty slot (every stored mask has at least one bit)
        private int mask = 63;
        private int count;

        private static int slot(long key, int mask) {
            long h = key * 0x9E3779B97F4A7C15L;
            return (int) (h ^ (h >>> 32)) & mask;
        }

        void or(long key, long value) {
            int i = slot(key, this.mask);
            while (this.bits[i] != 0L) {
                if (this.keys[i] == key) {
                    this.bits[i] |= value;
                    return;
                }
                i = (i + 1) & this.mask;
            }
            this.keys[i] = key;
            this.bits[i] = value;
            if (++this.count * 2 > this.keys.length) this.grow();
        }

        private void grow() {
            long[] oldKeys = this.keys, oldBits = this.bits;
            int cap = oldKeys.length << 1;
            this.keys = new long[cap];
            this.bits = new long[cap];
            this.mask = cap - 1;
            for (int j = 0; j < oldKeys.length; j++) {
                if (oldBits[j] == 0L) continue;
                int i = slot(oldKeys[j], this.mask);
                while (this.bits[i] != 0L) i = (i + 1) & this.mask;
                this.keys[i] = oldKeys[j];
                this.bits[i] = oldBits[j];
            }
        }

        long get(long key) {
            int i = slot(key, this.mask);
            while (this.bits[i] != 0L) {
                if (this.keys[i] == key) return this.bits[i];
                i = (i + 1) & this.mask;
            }
            return 0L;
        }
    }

    private volatile SectionBits sectionBits;

    private SectionBits sectionBits() {
        SectionBits bits = this.sectionBits;
        if (bits == null) {
            // built lazily on a network thread; a racing second build gives the same result
            SectionBits built = new SectionBits();
            java.util.function.LongConsumer add = key -> {
                int x = RevealField.unpackX(key), z = RevealField.unpackZ(key), y = RevealField.unpackY(key);
                long ck = ((long) (x >> 4) << 32) | ((z >> 4) & 0xFFFFFFFFL);
                built.or(ck, 1L << (((y >> 4) + 8) & 63));
            };
            if (this.packedReveal != null) {
                this.packedReveal.forEachLong(add);
            } else {
                for (long key : this.reveal) add.accept(key);
            }
            this.sectionBits = bits = built;
        }
        return bits;
    }

    /** True if any block of the 16x16x16 section (section coordinates, y = world Y >> 4) may be revealed. */
    public boolean touchesSection(int cx, int cz, int secY) {
        int minX = cx << 4, minY = secY << 4, minZ = cz << 4;
        int r = this.nearRadius;
        if (this.px + r >= minX && this.px - r <= minX + 15 && this.py + r >= minY && this.py - r <= minY + 15
                && this.pz + r >= minZ && this.pz - r <= minZ + 15) {
            return true;
        }
        if (this.reveal.isEmpty()) {
            return false;
        }
        long mask = this.sectionBits().get(((long) cx << 32) | (cz & 0xFFFFFFFFL));
        return mask != 0L && (mask & (1L << (((secY) + 8) & 63))) != 0;
    }

    /** True if any block of this chunk column may be revealed. */
    public boolean touchesChunk(int cx, int cz) {
        int minX = cx << 4, minZ = cz << 4, r = this.nearRadius;
        if (this.px + r >= minX && this.px - r <= minX + 15 && this.pz + r >= minZ && this.pz - r <= minZ + 15) {
            return true;
        }
        if (this.reveal.isEmpty()) {
            return false;
        }
        return this.sectionBits().get(((long) cx << 32) | (cz & 0xFFFFFFFFL)) != 0L;
    }

    public boolean sameReveal(FreecamView other) {
        return this.active == other.active && this.px == other.px && this.py == other.py && this.pz == other.pz
                && this.terrainFloorY == other.terrainFloorY && this.reveal.equals(other.reveal);
    }
}
