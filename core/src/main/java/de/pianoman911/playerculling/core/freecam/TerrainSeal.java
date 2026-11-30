package de.pianoman911.playerculling.core.freecam;

import java.util.function.BooleanSupplier;

/**
 * Terrain Protection: "is this player sealed in a cave?", answered from the occlusion cache.
 * <p>
 * A flood through open cells starts in the player's cell. If it reaches {@code ceilingY + 1} the player has a way
 * to the surface, so there is nothing to protect. If it runs out of cells before that, the player is sealed and
 * everything above his floor is faked. If it runs out of node budget (a huge cavern) the player is treated as
 * not sealed, like before.
 * <p>
 * Pure logic, no platform classes: the world is answered through a {@link RevealField.Passable}, which on the cull
 * threads is backed by the voxel cache of {@code ChunkOcclusionDataProvider} (no Bukkit access). Cells of chunks
 * whose data is not computed yet are reported closed by that callback and flagged through {@code unknownSeen}; such
 * a result is never trusted as "sealed" ({@link Verdict#UNKNOWN}), the caller keeps assuming sealed (fail closed)
 * and probes again later.
 */
public final class TerrainSeal {

    /** Max distance of the probe from the player, per axis. */
    public static final int RADIUS = 48;
    /** Node budget of one probe. */
    public static final int NODES = 20000;

    public enum Verdict {
        /** No way to the surface within the probe: fake the terrain. */
        SEALED,
        /** A way to the surface exists (or the cave is too big to be sealed): no fake terrain. */
        OPEN,
        /** Chunk data around the player is missing, the probe could not tell. */
        UNKNOWN
    }

    private TerrainSeal() {
    }

    /**
     * The first Y that is faked for a player standing at this block Y: two sections above his feet section, so
     * the real terrain around him stays intact and the floor rises in steps of 16 blocks while he climbs.
     */
    public static int stepFloor(int feetBlockY) {
        return ((feetBlockY >> 4) + 2) << 4;
    }

    /**
     * @param open         true if the cell is not a fully opaque cube; must return false for unknown cells
     * @param unknownSeen  true if {@code open} was asked about a cell of a chunk without data since it was reset
     *                     by the caller before this call
     */
    public static Verdict probe(int bx, int by, int bz, int ceilingY, RevealField.Passable open,
                                BooleanSupplier unknownSeen) {
        RevealField.Flood flood = RevealField.flood(bx, by, bz, RADIUS, NODES, ceilingY + 1, open);
        if (flood.reachedTarget()) {
            return Verdict.OPEN;
        }
        if (unknownSeen.getAsBoolean()) {
            return Verdict.UNKNOWN; // a missing chunk may hide the way out: can't call it sealed
        }
        return flood.exhausted() ? Verdict.OPEN : Verdict.SEALED;
    }
}
