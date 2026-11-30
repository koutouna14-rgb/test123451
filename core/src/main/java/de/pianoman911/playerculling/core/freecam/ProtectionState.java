package de.pianoman911.playerculling.core.freecam;

/**
 * Per player on/off state of the protection.
 * On at feet Y &gt;= protectionY, off below deepDeactivationY, in between on only while looking up or with an
 * open path to the surface. A hysteresis of 2 blocks avoids flapping on the borders.
 */
public final class ProtectionState {

    public static final int HYSTERESIS = 2;

    private final int protectionY;
    private final int deepY;
    private boolean active;

    public ProtectionState(int protectionY, int deepY) {
        this.protectionY = protectionY;
        this.deepY = deepY;
    }

    public boolean isActive() {
        return this.active;
    }

    /** @return true if the state changed */
    public boolean update(double feetY, boolean lookingUp, boolean openPath) {
        boolean next;
        if (this.active) {
            if (feetY < this.deepY - HYSTERESIS) {
                next = false;
            } else if (feetY >= this.protectionY - HYSTERESIS) {
                next = true;
            } else {
                next = lookingUp || openPath;
            }
        } else {
            if (feetY >= this.protectionY) {
                next = true;
            } else if (feetY < this.deepY) {
                next = false;
            } else {
                next = lookingUp || openPath;
            }
        }
        boolean changed = next != this.active;
        this.active = next;
        return changed;
    }
}
