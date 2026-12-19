package org.starquake.engine;

import io.aeron.Subscription;
import io.aeron.logbuffer.FragmentHandler;
import org.agrona.DirectBuffer;
import org.agrona.concurrent.Agent;
import org.starquake.codec.DecodeResult;
import org.starquake.codec.LadderQuote;
import org.starquake.codec.VendorQuoteCodec;
import org.starquake.sbe.InstrumentType;

/**
 * The ingress thread of a pricing instance: decode, keep our shard's pairs, cleanse, combine, store, announce. It polls
 * every feed handler's stream itself, so each pair has one writer however many vendors there are.
 *
 * <p>A feed is known by its position in the subscriptions, so keep their order the same for a replay.
 */
public final class IngressAgent implements Agent {
    private static final int FRAGMENT_LIMIT = 10;

    private final Subscription[] subscriptions;
    // One per subscription, so that a fragment knows which feed it came from.
    private final FragmentHandler[] handlers;
    private final int maxLpId;
    private final ShardConfig shard;
    private final Cleanser cleanser;
    private final CompositeBuilder builder;
    private final LatestBookStore store;
    private final ConflatingRing ring;
    private final IngressCounters counters;

    private final VendorQuoteCodec codec = new VendorQuoteCodec();
    private final LadderQuote quote = new LadderQuote();
    private final CompositeBook composite = new CompositeBook();

    public IngressAgent(ShardConfig shard, int maxLpId, Cleanser cleanser, LatestBookStore store,
                        ConflatingRing ring, IngressCounters counters, Subscription... subscriptions) {
        this.shard = shard;
        this.cleanser = cleanser;
        this.maxLpId = maxLpId;
        this.builder = new CompositeBuilder(shard.slotCount(), subscriptions.length, maxLpId);
        this.store = store;
        this.ring = ring;
        this.counters = counters;
        this.subscriptions = subscriptions.clone();
        this.handlers = new FragmentHandler[subscriptions.length];
        for (int i = 0; i < handlers.length; i++) {
            int feed = i;
            handlers[i] = (buffer, offset, length, header) -> onQuote(feed, buffer, offset, length);
        }
    }

    @Override
    public int doWork() {
        int work = 0;
        for (int feed = 0; feed < subscriptions.length; feed++) {
            work += subscriptions[feed].poll(handlers[feed], FRAGMENT_LIMIT);
        }
        return work;
    }

    private void onQuote(int feed, DirectBuffer buffer, int offset, int length) {
        counters.received.increment();
        if (codec.decode(buffer, offset, length, quote) != DecodeResult.OK) {
            counters.malformed.increment();
            return;
        }
        int slot = shard.slotOf(quote.pairId);
        if (slot == ShardConfig.NOT_OWNED) {
            counters.notOwned.increment();
            return;
        }
        if (quote.lpId < 1 || quote.lpId > maxLpId) {
            counters.unknownLp.increment();
            return;
        }
        // Books are kept per pair only, so anything but spot would mix with it.
        if (quote.instrumentType != InstrumentType.SPOT) {
            counters.notSpot.increment();
            return;
        }
        if (!hasValidLevels(quote)) {
            counters.badLevel.increment();
            return;
        }
        if (!cleanser.accept(quote)) {
            counters.dirty.increment();
            return;
        }
        builder.update(slot, feed, quote, composite);
        store.write(slot, composite);
        counters.bookUpdates.increment();
        if (ring.publish(slot)) {
            counters.published.increment();
        } else {
            counters.conflated.increment();
        }
    }

    private static boolean hasValidLevels(LadderQuote quote) {
        for (int i = 0; i < quote.levelCount; i++) {
            if (quote.volumes[i] <= 0 || quote.bids[i] <= 0 || quote.asks[i] <= 0) {
                return false;
            }
        }
        return true;
    }

    @Override
    public String roleName() {
        return "ingress";
    }
}
