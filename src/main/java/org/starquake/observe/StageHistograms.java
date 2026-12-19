package org.starquake.observe;

import org.HdrHistogram.Histogram;

/** How every histogram is made. They all share one layout, so any two can be added together. */
final class StageHistograms {
    /** One minute. Anything longer is recorded as this. */
    static final long HIGHEST_NANOS = 60_000_000_000L;
    /** A value is kept to one part in a thousand. */
    private static final int SIGNIFICANT_DIGITS = 3;

    private StageHistograms() {
    }

    static Histogram create() {
        return new Histogram(HIGHEST_NANOS, SIGNIFICANT_DIGITS);
    }

    /**
     * Never throws. The clocks of two processes may disagree slightly, which makes a short hop look negative: that counts
     * as 0.
     */
    static void record(Histogram histogram, long nanos) {
        histogram.recordValue(Math.clamp(nanos, 0, HIGHEST_NANOS));
    }
}
