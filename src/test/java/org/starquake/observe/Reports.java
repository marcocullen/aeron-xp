package org.starquake.observe;

import org.HdrHistogram.Histogram;

import java.util.EnumMap;
import java.util.Map;

/** Builds reports for tests. */
final class Reports {
    private Reports() {
    }

    static Histogram histogram(long... nanos) {
        Histogram histogram = StageHistograms.create();
        for (long value : nanos) {
            StageHistograms.record(histogram, value);
        }
        return histogram;
    }

    /** From a feed handler that timed only its total. */
    static ProcessReport feed(String process, long runId, long... totals) {
        Map<Stage, Histogram> stages = new EnumMap<>(Stage.class);
        if (totals.length > 0) {
            stages.put(Stage.FEED_TOTAL, histogram(totals));
        }
        return new ProcessReport(process, ProcessKind.FEED_HANDLER, runId, 0, Map.of("received", 1L), stages);
    }
}
