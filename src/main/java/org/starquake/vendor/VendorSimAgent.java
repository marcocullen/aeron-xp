package org.starquake.vendor;

import io.aeron.Publication;
import org.agrona.ExpandableDirectByteBuffer;
import org.agrona.concurrent.Agent;
import org.agrona.concurrent.NanoClock;
import org.agrona.concurrent.status.AtomicCounter;
import org.starquake.vendor.sbe.MessageHeaderEncoder;
import org.starquake.vendor.sbe.VendorTickEncoder;

import java.util.List;
import java.util.concurrent.TimeUnit;

/**
 * Plays the external vendor: one session streaming every liquidity provider's quotes for every pair, at a fixed rate.
 *
 * <p>It never waits for a consumer. If the publication will not take a tick, the tick is counted and dropped, and its
 * sequence number is still used up, so a receiver can see that something is missing.
 */
public final class VendorSimAgent implements Agent {
    private final Publication publication;
    private final List<SimPair> pairs;
    private final List<String> lpCodes;
    private final PriceModel prices;
    private final LadderBuilder ladder = new LadderBuilder();
    private final NanoClock clock;
    private final long intervalNanos;
    private final AtomicCounter sent;
    private final AtomicCounter dropped;

    private final ExpandableDirectByteBuffer buffer = new ExpandableDirectByteBuffer(256);
    private final MessageHeaderEncoder header = new MessageHeaderEncoder();
    private final VendorTickEncoder tick = new VendorTickEncoder();

    private long sequence;
    private long nextSendNanos;

    public VendorSimAgent(Publication publication, List<SimPair> pairs, List<String> lpCodes, long seed,
                          NanoClock clock, long messagesPerSecond, AtomicCounter sent, AtomicCounter dropped) {
        this.publication = publication;
        this.pairs = List.copyOf(pairs);
        this.lpCodes = List.copyOf(lpCodes);
        this.prices = new PriceModel(pairs, seed);
        this.clock = clock;
        this.intervalNanos = TimeUnit.SECONDS.toNanos(1) / messagesPerSecond;
        this.sent = sent;
        this.dropped = dropped;
        this.nextSendNanos = clock.nanoTime();
    }

    @Override
    public int doWork() {
        long now = clock.nanoTime();
        if (now - nextSendNanos < 0) {
            return 0;
        }
        // Schedule from the previous slot, not from now, so the average rate holds after a short stall.
        nextSendNanos += intervalNanos;

        int length = encodeNextTick(now);
        long result = publication.offer(buffer, 0, length);
        if (result == Publication.ADMIN_ACTION) {
            result = publication.offer(buffer, 0, length);
        }
        (result > 0 ? sent : dropped).increment();
        return 1;
    }

    private int encodeNextTick(long now) {
        // Every LP quotes a pair before we move to the next pair.
        int lpIndex = (int) (sequence % lpCodes.size());
        int pairIndex = (int) ((sequence / lpCodes.size()) % pairs.size());
        SimPair pair = pairs.get(pairIndex);
        ladder.build(prices.nextMid(pairIndex), pair.halfSpread());

        tick.wrapAndApplyHeader(buffer, 0, header)
                .sequence(sequence++)
                .sendTimeNanos(now)
                .symbol(pair.symbol())
                .lpCode(lpCodes.get(lpIndex))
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
