package org.starquake.control;

import io.aeron.Publication;
import io.aeron.Subscription;
import io.aeron.logbuffer.FragmentHandler;
import org.agrona.DirectBuffer;
import org.agrona.concurrent.Agent;
import org.agrona.concurrent.EpochClock;
import org.agrona.concurrent.NanoClock;
import org.starquake.codec.ClientQuote;
import org.starquake.codec.ClientQuoteCodec;
import org.starquake.codec.DecodeResult;
import org.starquake.refdata.ClientTier;
import org.starquake.refdata.PairRegistry;
import org.starquake.web.LatestSnapshot;

import java.util.concurrent.TimeUnit;

/**
 * The one thread of the control service that uses Aeron. It sends the configuration, reads what the pricing instances
 * send to every tier, and four times a second puts both together for the control panel. Requests reach it only through
 * the {@link ConfigStore}, so it never waits for a browser or the disk.
 */
final class ControlAgent implements Agent {
    private static final long SNAPSHOT_INTERVAL_NANOS = TimeUnit.SECONDS.toNanos(1) / RateMeter.LOOKS_PER_SECOND;
    private static final int FRAGMENT_LIMIT = 50;

    private final ConfigStore store;
    private final ConfigSender sender;
    private final Subscription[] subscriptions;
    private final FragmentHandler[] handlers = new FragmentHandler[ClientTier.COUNT];
    private final PairRegistry pairs;
    private final LatestSnapshot snapshots;
    private final NanoClock clock;
    private final EpochClock timeOfDay;

    private final ClientQuoteCodec codec = new ClientQuoteCodec();
    private final ClientQuote quote = new ClientQuote();
    /** By {@link ConfigStore#index}. */
    private final LiveCell[] live;
    private long now;
    private long nextSnapshotNanos;
    private boolean complained;

    /** @param subscriptions one for each tier, by {@link ClientTier#id} */
    ControlAgent(ConfigStore store, Publication config, Subscription[] subscriptions, PairRegistry pairs,
                 LatestSnapshot snapshots, NanoClock clock, EpochClock timeOfDay) {
        this.store = store;
        this.subscriptions = subscriptions;
        this.pairs = pairs;
        this.snapshots = snapshots;
        this.clock = clock;
        this.timeOfDay = timeOfDay;
        now = clock.nanoTime();
        sender = new ConfigSender(config, now);
        // The first one at once, so a browser never waits for an answer.
        nextSnapshotNanos = now;
        for (int tierId = 0; tierId < handlers.length; tierId++) {
            int expected = tierId;
            handlers[tierId] = (buffer, offset, length, header) -> onQuote(expected, buffer, offset, length);
        }
        live = new LiveCell[store.cells().length];
        for (int i = 0; i < live.length; i++) {
            live[i] = new LiveCell(now);
        }
    }

    @Override
    public int doWork() {
        now = clock.nanoTime();
        int work = sender.send(store.cells(), now);
        for (int tierId = 0; tierId < subscriptions.length; tierId++) {
            work += subscriptions[tierId].poll(handlers[tierId], FRAGMENT_LIMIT);
        }
        if (now - nextSnapshotNanos >= 0) {
            nextSnapshotNanos += SNAPSHOT_INTERVAL_NANOS;
            if (now - nextSnapshotNanos >= 0) {
                nextSnapshotNanos = now + SNAPSHOT_INTERVAL_NANOS;
            }
            snapshots.publish(DeskSnapshot.json(pairs, store.cells(), live, timeOfDay.time(), now));
            work++;
        }
        return work;
    }

    private void onQuote(int tierId, DirectBuffer buffer, int offset, int length) {
        DecodeResult result = codec.decode(buffer, offset, length, quote);
        if (result == DecodeResult.OK && quote.tierId == tierId && quote.pairId >= 1
                && quote.pairId <= pairs.maxPairId()) {
            live[ConfigStore.index(quote.pairId, tierId)].onQuote(quote, now);
        } else if (!complained) {
            // Most likely an instance of another version. Once is enough: it will send thousands.
            complained = true;
            System.err.printf("Ignoring quotes we cannot use. The first, on stream %d: %s, pair %d, tier %d%n",
                    ClientTier.of(tierId).streamId, result, quote.pairId, quote.tierId);
        }
    }

    @Override
    public String roleName() {
        return "control-service";
    }
}
