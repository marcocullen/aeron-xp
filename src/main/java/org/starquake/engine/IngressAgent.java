package org.starquake.engine;

import io.aeron.Subscription;
import io.aeron.logbuffer.FragmentHandler;
import io.aeron.logbuffer.Header;
import org.agrona.DirectBuffer;
import org.agrona.concurrent.Agent;
import org.starquake.codec.DecodeResult;
import org.starquake.codec.LadderQuote;
import org.starquake.codec.VendorQuoteCodec;

/**
 * The ingress thread of a pricing instance: decode, keep our shard's pairs, cleanse, combine, store, announce. It polls
 * every feed handler's stream itself, so each pair has one writer however many vendors there are.
 */
public final class IngressAgent implements Agent, FragmentHandler {
    private static final int FRAGMENT_LIMIT = 10;

    private final Subscription[] subscriptions;
    private final ShardConfig shard;
    private final Cleanser cleanser;
    private final CompositeBuilder builder;
    private final LatestBookStore store;
    private final ConflatingRing ring;
    private final IngressCounters counters;

    private final VendorQuoteCodec codec = new VendorQuoteCodec();
    private final LadderQuote quote = new LadderQuote();
    private final CompositeBook composite = new CompositeBook();

    public IngressAgent(ShardConfig shard, Cleanser cleanser, LatestBookStore store, ConflatingRing ring,
                        IngressCounters counters, Subscription... subscriptions) {
        this.shard = shard;
        this.cleanser = cleanser;
        this.builder = new CompositeBuilder(shard.slotCount());
        this.store = store;
        this.ring = ring;
        this.counters = counters;
        this.subscriptions = subscriptions.clone();
    }

    @Override
    public int doWork() {
        int work = 0;
        for (Subscription subscription : subscriptions) {
            work += subscription.poll(this, FRAGMENT_LIMIT);
        }
        return work;
    }

    @Override
    public void onFragment(DirectBuffer buffer, int offset, int length, Header header) {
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
        if (!cleanser.accept(quote)) {
            counters.dirty.increment();
            return;
        }
        builder.update(slot, quote, composite);
        store.write(slot, composite);
        counters.bookUpdates.increment();
        if (ring.publish(slot)) {
            counters.published.increment();
        } else {
            counters.conflated.increment();
        }
    }

    @Override
    public String roleName() {
        return "ingress";
    }
}
