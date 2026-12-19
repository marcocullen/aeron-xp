package org.starquake.observe;

import io.aeron.FragmentAssembler;
import io.aeron.Subscription;
import org.agrona.concurrent.Agent;
import org.agrona.concurrent.EpochClock;
import org.agrona.concurrent.NanoClock;
import org.starquake.web.LatestSnapshot;

import java.util.concurrent.TimeUnit;

/** Collects the reports of all processes, and once a second makes a snapshot of them for the dashboard. */
final class ObservationServiceAgent implements Agent {
    private static final long SNAPSHOT_INTERVAL_NANOS = TimeUnit.SECONDS.toNanos(1);
    private static final int FRAGMENT_LIMIT = 100;

    private final Subscription subscription;
    private final LatestSnapshot snapshots;
    private final NanoClock clock;
    private final EpochClock timeOfDay;

    private final ProcessReportCodec codec = new ProcessReportCodec();
    private final ProcessHistories histories = new ProcessHistories();
    // A report is larger than one packet, so it arrives in pieces.
    private final FragmentAssembler assembler;
    private long nextSnapshotNanos;

    ObservationServiceAgent(Subscription subscription, LatestSnapshot snapshots, NanoClock clock, EpochClock timeOfDay) {
        this.subscription = subscription;
        this.snapshots = snapshots;
        this.clock = clock;
        this.timeOfDay = timeOfDay;
        assembler = new FragmentAssembler((buffer, offset, length, header) ->
                histories.add(codec.decode(buffer, offset), clock.nanoTime()));
        // The first one at once, so a browser never waits for an answer.
        nextSnapshotNanos = clock.nanoTime();
    }

    @Override
    public int doWork() {
        int work = subscription.poll(assembler, FRAGMENT_LIMIT);
        long now = clock.nanoTime();
        if (now - nextSnapshotNanos >= 0) {
            nextSnapshotNanos += SNAPSHOT_INTERVAL_NANOS;
            if (now - nextSnapshotNanos >= 0) {
                nextSnapshotNanos = now + SNAPSHOT_INTERVAL_NANOS;
            }
            snapshots.publish(SnapshotJson.write(histories.inOrder(), timeOfDay.time(), now));
            work++;
        }
        return work;
    }

    @Override
    public String roleName() {
        return "observation-service";
    }
}
