package org.starquake.observe;

import io.aeron.Publication;
import org.HdrHistogram.Histogram;
import org.agrona.ExpandableArrayBuffer;
import org.agrona.concurrent.Agent;
import org.agrona.concurrent.NanoClock;
import org.agrona.concurrent.status.CountersReader;

import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;

/**
 * Runs on the observer thread. It turns the ring's records into one histogram per stage, and once a second sends them to
 * the observation service and starts them again from empty.
 *
 * <p>If the service is not there, or is behind, that second is dropped. Nothing waits for it.
 */
final class ObserverAgent implements Agent {
    private static final long REPORT_INTERVAL_NANOS = TimeUnit.SECONDS.toNanos(1);
    private static final int DRAIN_LIMIT = 1_000;

    private final String process;
    private final ProcessKind kind;
    private final ObservationRing ring;
    private final CountersReader counters;
    private final Publication publication;
    private final NanoClock clock;

    private final long runId = ThreadLocalRandom.current().nextLong();
    private final Map<Stage, Histogram> histograms = new EnumMap<>(Stage.class);
    private final ProcessReportCodec codec = new ProcessReportCodec();
    private final ExpandableArrayBuffer message = new ExpandableArrayBuffer(64 * 1024);

    private long nextReportNanos;
    private volatile String summary = "";

    ObserverAgent(String process, ProcessKind kind, int ringCapacity, CountersReader counters, Publication publication,
                  NanoClock clock) {
        this.process = process;
        this.kind = kind;
        this.counters = counters;
        this.publication = publication;
        this.clock = clock;
        for (Stage stage : Stage.values()) {
            histograms.put(stage, StageHistograms.create());
        }
        ring = new ObservationRing(ringCapacity,
                (stage, nanos) -> StageHistograms.record(histograms.get(stage), nanos));
        nextReportNanos = clock.nanoTime() + REPORT_INTERVAL_NANOS;
    }

    ObservationRing ring() {
        return ring;
    }

    /** The last second in one line. Any thread may ask. */
    String summary() {
        return summary;
    }

    @Override
    public int doWork() {
        int drained = ring.drain(DRAIN_LIMIT);
        long now = clock.nanoTime();
        if (now - nextReportNanos < 0) {
            return drained;
        }
        nextReportNanos += REPORT_INTERVAL_NANOS;
        if (now - nextReportNanos >= 0) {
            // This thread was stalled for over a second. Carry on from here instead of sending a burst.
            nextReportNanos = now + REPORT_INTERVAL_NANOS;
        }
        report();
        return drained + 1;
    }

    private void report() {
        Map<String, Long> totals = new LinkedHashMap<>();
        counters.forEach((value, counterId, label) -> totals.put(label, value));
        Map<Stage, Histogram> seen = new EnumMap<>(histograms);
        seen.values().removeIf(histogram -> histogram.getTotalCount() == 0);

        long lost = ring.lost();
        summary = summarise(histograms.get(kind.headline), lost);
        try {
            if (publication.isConnected()) {
                int length = codec.encode(new ProcessReport(process, kind, runId, lost, totals, seen), message);
                publication.offer(message, 0, length);
            }
        } finally {
            // Whether or not it went, this second is over.
            seen.values().forEach(Histogram::reset);
        }
    }

    private String summarise(Histogram histogram, long lost) {
        return "%s: count=%d p50=%dns p99=%dns p99.9=%dns lostRecords=%d".formatted(kind.headline.key,
                histogram.getTotalCount(), histogram.getValueAtPercentile(50), histogram.getValueAtPercentile(99),
                histogram.getValueAtPercentile(99.9), lost);
    }

    @Override
    public String roleName() {
        return "observer";
    }
}
