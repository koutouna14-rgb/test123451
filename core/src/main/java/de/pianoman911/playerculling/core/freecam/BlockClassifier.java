package de.pianoman911.playerculling.core.freecam;

/**
 * Version independent view on block state ids (global palette ids). Implemented by the NMS module.
 */
public interface BlockClassifier {

    /** Id of the default air state. */
    int airId();

    boolean isAir(int id);

    /**
     * Air, water, plants, snow layers... everything which does not count as a roof when scanning a column from
     * the top (used for the sky exposure of a column).
     */
    boolean isNonRoof(int id);

    /**
     * Plain natural rock which may be copied into hidden areas (stone, deepslate with axis y, dirt, ...).
     * Must be false for giveaway blocks: rotated deepslate, calcite, cobblestone, ores, player made blocks.
     */
    boolean isFillable(int id);
}
