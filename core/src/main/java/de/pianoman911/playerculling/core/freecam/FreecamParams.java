package de.pianoman911.playerculling.core.freecam;

/** Immutable settings of the masking, taken from the config. */
public record FreecamParams(int ceilingY, int voidY, boolean smartFill, int maxPaletteSize, int fallbackId) {
}
