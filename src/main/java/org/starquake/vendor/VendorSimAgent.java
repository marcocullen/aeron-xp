package org.starquake.vendor;

import io.aeron.Publication;
import org.agrona.ExpandableDirectByteBuffer;
import org.agrona.concurrent.Agent;
import org.agrona.concurrent.NanoClock;
import org.agrona.concurrent.status.AtomicCounter;
import org.starquake.vendor.sbe.MessageHeaderEncoder;
import org.starquake.vendor.sbe.VendorTickEncoder;

import java.util.SplittableRandom;
import java.util.concurrent.TimeUnit;

/**
 * Plays the external vendor: one session streaming every liquidity provider's quotes for every pair, in bursts around
 * an average rate. The same seed and clock give the same ticks.
 *
 * <p>It never waits for a consumer. If the publication will not take a tick, the tick is counted and dropped, and its
 * sequence number is still used up, so a receiver can see that something is missing.
 */
public final class VendorSimAgent implements Agent {
    /** If the thread stops for longer than this, the market stops with it. So there is never much to catch up on. */
    static final long MAX_STALL_NANOS = TimeUnit.MILLISECONDS.toNanos(100);

    private final Publication publication;
    private final PriceModel prices;
    private final TickSchedule schedule;
    private final TickPacer pacer;
    private final LadderBuilder ladder = new LadderBuilder();
    private final NanoClock clock;
    private final AtomicCounter sent;
    private final AtomicCounter dropped;

    private final ExpandableDirectByteBuffer buffer = new ExpandableDirectByteBuffer(256);
    private final MessageHeaderEncoder header = new MessageHeaderEncoder();
    private final VendorTickEncoder tick = new VendorTickEncoder();

    private long sequence;
    private long lastNanos;
    /** Time as the market has lived it: the clock's, without the long stalls. */
    private long marketNanos;

    public VendorSimAgent(Publication publication, long seed, NanoClock clock, long ticksPerSecond, AtomicCounter sent,
                          AtomicCounter dropped) {
        // A generator each, so that the traffic cannot influence the prices.
        SplittableRandom random = new SplittableRandom(seed);
        this.publication = publication;
        this.prices = new PriceModel(random.split());
        this.schedule = new TickSchedule(random.split());
        this.pacer = new TickPacer(random.split(), ticksPerSecond);
        this.clock = clock;
        this.sent = sent;
        this.dropped = dropped;
        this.lastNanos = clock.nanoTime();
    }

    /**
     * Sends at most one tick. While more are due the runner calls again at once, without idling, so that is enough to
     * catch up after a sleep, and each tick carries the time at which it was really sent.
     */
    @Override
    public int doWork() {
        long now = clock.nanoTime();
        marketNanos += Math.min(now - lastNanos, MAX_STALL_NANOS);
        lastNanos = now;
        prices.advanceTo(marketNanos);
        pacer.advanceTo(marketNanos);
        if (!pacer.take()) {
            return 0;
        }

        int length = encodeNextTick(now);
        long result = publication.offer(buffer, 0, length);
        if (result == Publication.ADMIN_ACTION) {
            result = publication.offer(buffer, 0, length);
        }
        (result > 0 ? sent : dropped).increment();
        return 1;
    }

    private int encodeNextTick(long now) {
        int source = schedule.nextSource();
        int pairIndex = SimMarket.pairIndex(source);
        int lpIndex = SimMarket.lpIndex(source);
        SimPair pair = SimMarket.PAIRS.get(pairIndex);
        ladder.build(prices.mid(pairIndex, lpIndex), prices.halfSpread(pairIndex, lpIndex));

        tick.wrapAndApplyHeader(buffer, 0, header)
                .sequence(sequence++)
                .sendTimeNanos(now)
                .symbol(pair.symbol())
                .lpCode(SimMarket.LP_CODES.get(lpIndex))
                .exponent((byte) pair.exponent());

        VendorTickEncoder.BandsEncoder bands = tick.bandsCount(ladder.bandCount());
        for (int band = 0; band < ladder.bandCount(); band++) {
            bands.next().size(ladder.size(band)).bidMantissa(ladder.bid(band)).askMantissa(ladder.ask(band));
        }
        return MessageHeaderEncoder.ENCODED_LENGTH + tick.encodedLength();
    }

    @Override
    public String roleName() {
        return "vendor-sim";
    }
}
