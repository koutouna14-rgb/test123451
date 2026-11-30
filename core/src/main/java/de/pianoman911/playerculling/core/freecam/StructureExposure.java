package de.pianoman911.playerculling.core.freecam;

/**
 * How a Y range relates to the hidden range [world min .. ceilingY] of the Anti-FreeCam. Pure logic for the
 * structures command. "Inside" only means the blocks are in the range: they are masked only while they are under
 * the roof of their column and not revealed to the player (see {@code ChunkMasker#mask}).
 */
public final class StructureExposure {

    public enum Kind {
        /** maxY &lt;= ceilingY: all of it is in the hidden range. */
        INSIDE,
        /** The range crosses ceilingY: the part above stays real. */
        STRADDLES,
        /** minY &gt; ceilingY: not covered by the hidden range. */
        ABOVE
    }

    private StructureExposure() {
    }

    public static Kind classify(int minY, int maxY, int ceilingY) {
        if (maxY <= ceilingY) return Kind.INSIDE;
        if (minY <= ceilingY) return Kind.STRADDLES;
        return Kind.ABOVE;
    }
}
