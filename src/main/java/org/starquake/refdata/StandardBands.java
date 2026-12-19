package org.starquake.refdata;

/** The sizes we price, smallest first, in units of base currency. The same for every pair and tier. */
public final class StandardBands {
    private static final long[] VOLUMES = {1_000_000, 5_000_000, 10_000_000, 25_000_000};
    public static final int COUNT = VOLUMES.length;

    private StandardBands() {
    }

    public static long volume(int band) {
        return VOLUMES[band];
    }

    /** A copy. */
    public static long[] volumes() {
        return VOLUMES.clone();
    }
}
