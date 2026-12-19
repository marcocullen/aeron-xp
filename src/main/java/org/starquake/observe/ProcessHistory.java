package org.starquake.observe;

import org.HdrHistogram.Histogram;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.EnumMap;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/**
 * What the service knows about one run of one process: its last ten reports, and everything since it was first heard.
 * Histograms are added together. Percentiles cannot be: the average of ten p99s is not the p99 of the ten seconds.
 */
final class ProcessHistory {
    private static final int WINDOW_REPORTS = 10;
    private static final long WINDOW_NANOS = TimeUnit.SECONDS.toNanos(WINDOW_REPORTS);
    /** Reports arrive a second apart. Once one is this late, the last one no longer says what is happening now. */
    private static final long LAST_SECOND_EXPIRY_NANOS = TimeUnit.SECONDS.toNanos(2);

    private record Arrival(long nanos, ProcessReport report) {
    }

    private final Deque<Arrival> recent = new ArrayDeque<>();
    private final Map<Stage, Histogram> sinceStart = new EnumMap<>(Stage.class);
    private Arrival latest;

    ProcessHistory(ProcessReport first, long now) {
        add(first, now);
    }

    void add(ProcessReport report, long now) {
        latest = new Arrival(now, report);
        recent.addLast(latest);
        if (recent.size() > WINDOW_REPORTS) {
            recent.removeFirst();
        }
        report.stages().forEach((stage, histogram) ->
                sinceStart.computeIfAbsent(stage, key -> StageHistograms.create()).add(histogram));
    }

    /** The latest report, for what it counts since the process started. */
    ProcessReport latest() {
        return latest.report();
    }

    long silentNanos(long now) {
        return now - latest.nanos();
    }

    Histogram lastSecond(Stage stage, long now) {
        Histogram histogram = silentNanos(now) < LAST_SECOND_EXPIRY_NANOS ? latest().stages().get(stage) : null;
        return histogram != null ? histogram : StageHistograms.create();
    }

    Histogram lastTenSeconds(Stage stage, long now) {
        Histogram merged = StageHistograms.create();
        for (Arrival arrival : recent) {
            Histogram histogram = arrival.report().stages().get(stage);
            if (histogram != null && now - arrival.nanos() < WINDOW_NANOS) {
                merged.add(histogram);
            }
        }
        return merged;
    }

    Histogram sinceStart(Stage stage) {
        Histogram histogram = sinceStart.get(stage);
        return histogram != null ? histogram : StageHistograms.create();
    }
}
