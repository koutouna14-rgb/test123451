package de.pianoman911.playerculling.core.freecam;

/**
 * Per player state of Terrain Protection, used by {@code BaseFinderCuller} on the cull thread only (not thread
 * safe, no platform classes, no clock of its own: every method gets the time it should work with).
 * <p>
 * Lifecycle, all decided from occlusion data:
 * <ol>
 *   <li>{@link #begin}: fail closed start. A player below {@code ceilingY} is assumed sealed, so the first
 *   chunks he gets already have the fake surface; a player at or above it has no terrain protection.</li>
 *   <li>{@link #probeDue} / {@link #record}: the sealed check ({@link TerrainSeal#probe}) runs every
 *   {@value #RETRY_MS} ms until it has an answer. {@link TerrainSeal.Verdict#UNKNOWN} (chunks missing) keeps the
 *   sealed assumption; after {@value #DECIDE_AFTER_MS} ms it becomes a <i>provisional</i> sealed verdict which is
 *   checked again whenever the world data changed, so a late loading neighbour chunk can still lift it.</li>
 *   <li>{@link #step}: every pass. The floor rises in 16 block steps while the player climbs and ends when he
 *   reaches {@code ceilingY}.</li>
 * </ol>
 */
public final class TerrainTracker {

    public static final long RETRY_MS = 250L;
    public static final long DECIDE_AFTER_MS = 5000L;
    public static final long PROVISIONAL_RECHECK_MS = 1000L;

    private boolean begun;
    private boolean checked;
    private boolean provisional;
    private long firstTryMs = -1L;
    private long lastTryMs = Long.MIN_VALUE / 2;
    private int lastVersion;
    private int floor = FreecamView.NO_TERRAIN;

    /** Forget everything (teleport, world change, release): the next pass starts with {@link #begin}. */
    public void clear() {
        this.begun = false;
        this.checked = false;
        this.provisional = false;
        this.firstTryMs = -1L;
        this.lastTryMs = Long.MIN_VALUE / 2;
        this.lastVersion = 0;
        this.floor = FreecamView.NO_TERRAIN;
    }

    public boolean begun() {
        return this.begun;
    }

    /** @return the current floor, {@link FreecamView#NO_TERRAIN} if there is no terrain protection */
    public int floor() {
        return this.floor;
    }

    /** True once the answer is final (not assumed and not provisional). */
    public boolean settled() {
        return this.checked && !this.provisional;
    }

    public void begin(double feetY, int ceilingY) {
        this.begun = true;
        this.provisional = false;
        if (feetY >= ceilingY) {
            this.floor = FreecamView.NO_TERRAIN; // on the surface already
            this.checked = true;
        } else {
            this.floor = TerrainSeal.stepFloor(floor(feetY));
            this.checked = false;
        }
    }

    /**
     * @param version {@code PlatformWorld#getBlockCullVersion()}, changes whenever occlusion data changed
     * @return true if the sealed check should run now
     */
    public boolean probeDue(long now, int version) {
        if (!this.begun || this.settled()) {
            return false;
        }
        if (!this.checked) {
            return now - this.lastTryMs >= RETRY_MS;
        }
        return version != this.lastVersion && now - this.lastTryMs >= PROVISIONAL_RECHECK_MS;
    }

    public void record(TerrainSeal.Verdict verdict, long now, int version, double feetY) {
        this.lastTryMs = now;
        this.lastVersion = version;
        if (this.firstTryMs < 0L) {
            this.firstTryMs = now;
        }
        int step = TerrainSeal.stepFloor(floor(feetY));
        switch (verdict) {
            case OPEN -> {
                this.floor = FreecamView.NO_TERRAIN;
                this.checked = true;
                this.provisional = false;
            }
            case SEALED -> {
                this.floor = this.floor == FreecamView.NO_TERRAIN ? step : Math.max(this.floor, step);
                this.checked = true;
                this.provisional = false;
            }
            case UNKNOWN -> {
                if (now - this.firstTryMs >= DECIDE_AFTER_MS) {
                    this.floor = this.floor == FreecamView.NO_TERRAIN ? step : Math.max(this.floor, step);
                    this.checked = true;
                    this.provisional = true; // sealed for now, looked at again when the world data changes
                }
                // else: keep assuming sealed and try again
            }
        }
    }

    /** Every pass: rise while climbing, end at the ceiling. @return the floor after this step */
    public int step(double feetY, int ceilingY) {
        if (!this.begun || this.floor == FreecamView.NO_TERRAIN) {
            return FreecamView.NO_TERRAIN;
        }
        if (feetY >= ceilingY) {
            this.floor = FreecamView.NO_TERRAIN; // made it out
            this.checked = true;
            this.provisional = false;
            return this.floor;
        }
        int next = TerrainSeal.stepFloor(floor(feetY));
        if (next > this.floor) {
            this.floor = next; // turns real in steps while climbing
        }
        return this.floor;
    }

    private static int floor(double value) {
        return (int) Math.floor(value);
    }
}
