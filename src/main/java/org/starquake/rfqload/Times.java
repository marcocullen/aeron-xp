package org.starquake.rfqload;

import org.HdrHistogram.Histogram;

/** A histogram of times, kept to one part in a thousand. */
final class Times {
    /** One minute. Anything longer is recorded as this. */
    static final long HIGHEST_NANOS = 60_000_000_000L;
    private static final int SIGNIFICANT_DIGITS = 3;

    final Histogram histogram = new Histogram(HIGHEST_NANOS, SIGNIFICANT_DIGITS);

    /** Times below 0, which count as 0. More than a few mean that the clocks of two processes do not compare. */
    private long negative;

    void record(long nanos) {
        negative += nanos < 0 ? 1 : 0;
        histogram.recordValue(Math.clamp(nanos, 0, HIGHEST_NANOS));
    }

    long percentile(double percent) {
        return histogram.getTotalCount() == 0 ? 0 : histogram.getValueAtPercentile(percent);
    }

    long max() {
        return histogram.getMaxValue();
    }

    String toJson() {
        return "{\"count\":" + histogram.getTotalCount() + ",\"p50\":" + percentile(50) + ",\"p99\":" + percentile(99)
                + ",\"p999\":" + percentile(99.9) + ",\"max\":" + max() + ",\"negative\":" + negative + "}";
    }
}
