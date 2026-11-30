package de.pianoman911.playerculling.core.freecam;

import java.util.AbstractSet;
import java.util.Iterator;
import java.util.NoSuchElementException;
import java.util.function.LongConsumer;

/**
 * Insert-only set of primitive longs (open addressing). Drop-in {@link java.util.Set Set&lt;Long&gt;} for the
 * reveal data, but without the boxing and node garbage of {@code HashSet<Long>}: lookups with {@link #contains(long)}
 * allocate nothing. Not thread safe while it is being filled; once published it is only read.
 */
public final class PackedSet extends AbstractSet<Long> {

    private long[] table;
    private int mask;
    private int size;       // without the zero key
    private boolean hasZero; // 0 is the empty marker of the table, so it is tracked separately
    private int threshold;
    private long hash;      // order independent content hash, for cheap "not equal" answers

    public PackedSet() {
        this(16);
    }

    public PackedSet(int expected) {
        int cap = 16;
        while (cap * 3 / 4 < expected) cap <<= 1;
        this.table = new long[cap];
        this.mask = cap - 1;
        this.threshold = cap * 3 / 4;
    }

    private static int slot(long key, int mask) {
        long h = key * 0x9E3779B97F4A7C15L;
        return (int) (h ^ (h >>> 32)) & mask;
    }

    private static long mix(long key) {
        long h = key * 0x9E3779B97F4A7C15L;
        return h ^ (h >>> 29);
    }

    @Override
    public int size() {
        return this.size + (this.hasZero ? 1 : 0);
    }

    @Override
    public boolean isEmpty() {
        return this.size == 0 && !this.hasZero;
    }

    public boolean contains(long key) {
        if (key == 0L) return this.hasZero;
        long[] t = this.table;
        int m = this.mask;
        int i = slot(key, m);
        long k;
        while ((k = t[i]) != 0L) {
            if (k == key) return true;
            i = (i + 1) & m;
        }
        return false;
    }

    @Override
    public boolean contains(Object o) {
        return o instanceof Long l && this.contains(l.longValue());
    }

    /** @return true if the key was not present */
    public boolean add(long key) {
        if (key == 0L) {
            if (this.hasZero) return false;
            this.hasZero = true;
            this.hash += mix(0L);
            return true;
        }
        long[] t = this.table;
        int m = this.mask;
        int i = slot(key, m);
        long k;
        while ((k = t[i]) != 0L) {
            if (k == key) return false;
            i = (i + 1) & m;
        }
        t[i] = key;
        this.hash += mix(key);
        if (++this.size > this.threshold) this.grow();
        return true;
    }

    @Override
    public boolean add(Long key) {
        return this.add(key.longValue());
    }

    private void grow() {
        long[] old = this.table;
        int cap = old.length << 1;
        long[] t = new long[cap];
        int m = cap - 1;
        for (long k : old) {
            if (k == 0L) continue;
            int i = slot(k, m);
            while (t[i] != 0L) i = (i + 1) & m;
            t[i] = k;
        }
        this.table = t;
        this.mask = m;
        this.threshold = cap * 3 / 4;
    }

    /** Iterates without boxing. */
    public void forEachLong(LongConsumer consumer) {
        if (this.hasZero) consumer.accept(0L);
        for (long k : this.table) {
            if (k != 0L) consumer.accept(k);
        }
    }

    @Override
    public Iterator<Long> iterator() {
        return new Iterator<>() {
            private int next = PackedSet.this.hasZero ? -1 : this.advance(0);

            private int advance(int from) {
                long[] t = PackedSet.this.table;
                for (int i = from; i < t.length; i++) {
                    if (t[i] != 0L) return i;
                }
                return t.length;
            }

            @Override
            public boolean hasNext() {
                return this.next < PackedSet.this.table.length;
            }

            @Override
            public Long next() {
                if (!this.hasNext()) throw new NoSuchElementException();
                long v = this.next == -1 ? 0L : PackedSet.this.table[this.next];
                this.next = this.advance(this.next + 1);
                return v;
            }
        };
    }

    /** Order independent hash of the content (equal sets have equal values). */
    public long contentHash() {
        return this.hash;
    }

    @Override
    public boolean equals(Object o) {
        if (o == this) return true;
        if (o instanceof PackedSet other) {
            if (other.size() != this.size() || other.hash != this.hash) return false;
            if (this.hasZero && !other.hasZero) return false;
            for (long k : this.table) {
                if (k != 0L && !other.contains(k)) return false;
            }
            return true;
        }
        return super.equals(o);
    }

    @Override
    public int hashCode() {
        return super.hashCode();
    }
}
