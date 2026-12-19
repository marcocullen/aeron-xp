package org.starquake.control;

import java.util.Arrays;
import java.util.concurrent.TimeUnit;

/** How many of something there were in the last second. It is looked at four times a second, and remembers the last four. */
final class RateMeter {
    static final int LOOKS_PER_SECOND = 4;
    private static final double SECOND_NANOS = TimeUnit.SECONDS.toNanos(1);

    private final long[] totals = new long[LOOKS_PER_SECOND];
    private final long[] times = new long[LOOKS_PER_SECOND];
    private int oldest;
    private long total;

    RateMeter(long now) {
        Arrays.fill(times, now);
    }

    void count() {
        total++;
    }

    /** Call it {@link #LOOKS_PER_SECOND} times a second. To one decimal. */
    double perSecond(long now) {
        long counted = total - totals[oldest];
        // A late look covers more than a second. In the first second there is less, but a lone quote is not "4 a second".
        double seconds = Math.max(1, (now - times[oldest]) / SECOND_NANOS);
        totals[oldest] = total;
        times[oldest] = now;
        oldest = (oldest + 1) % LOOKS_PER_SECOND;
        return Math.round(counted / seconds * 10) / 10.0;
    }
}
