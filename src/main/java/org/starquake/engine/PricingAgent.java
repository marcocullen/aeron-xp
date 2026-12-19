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
 * A whole pricing instance on one thread. Each duty cycle takes in what the feeds have, then prices the one pair that has
 * waited longest. While a pair is being priced, new quotes wait in Aeron's buffers, and the next cycle folds them into
 * the latest price per pair. The busier it gets, the more it conflates.
 *
 * <p>A feed is known by its position in the subscriptions, so keep their order the same for a replay.
 */
public final class PricingAgent implements Agent {
    /**
     * Per feed and cycle. Larger folds more of a burst into one price; smaller gets to the next pair sooner.
     */
    static final int FRAGMENT_LIMIT = 32;

    private final Subscription[] subscriptions;
    // One per subscription, so that a fragment knows which feed it came from.
    private final FragmentHandler[] handlers;
    private final int maxLpId;
    private final ShardConfig shard;
    private final Cleanser cleanser;
    private final LatestQuotes quotes;
    private final Aggregator aggregator;
    private final BookHandler bookHandler;
    private final PricingCounters counters;

    private final DirtyPairs dirty;
    private final VendorQuoteCodec codec = new VendorQuoteCodec();
    private final LadderQuote quote = new LadderQuote();
    private final CompositeBook book;

    /** @param bands the sizes we price, ascending */
    public PricingAgent(ShardConfig shard, int maxLpId, long[] bands, Cleanser cleanser, Aggregator aggregator,
                        BookHandler bookHandler, PricingCounters counters, Subscription... subscriptions) {
        this.shard = shard;
        this.maxLpId = maxLpId;
        this.cleanser = cleanser;
        this.aggregator = aggregator;
        this.bookHandler = bookHandler;
        this.counters = counters;
        this.quotes = new LatestQuotes(shard.slotCount(), subscriptions.length, maxLpId, bands);
        this.book = new CompositeBook(bands);
        this.dirty = new DirtyPairs(shard.slotCount());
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
        // One pair, then back to the feeds: pricing every dirty pair first could leave them unread long enough to fill
        // the receive window, and the later pairs would be priced from older quotes.
        return work + priceNext();
    }

    private void onQuote(int feed, DirectBuffer buffer, int offset, int length) {
        counters.received.incrementOrdered();
        if (codec.decode(buffer, offset, length, quote) != DecodeResult.OK) {
            counters.malformed.incrementOrdered();
            return;
        }
        int slot = shard.slotOf(quote.pairId);
        if (slot == ShardConfig.NOT_OWNED) {
            counters.notOwned.incrementOrdered();
            return;
        }
        if (quote.lpId < 1 || quote.lpId > maxLpId) {
            counters.unknownLp.incrementOrdered();
            return;
        }
        // Books are kept per pair only, so anything but spot would mix with it.
        if (quote.instrumentType != InstrumentType.SPOT) {
            counters.notSpot.incrementOrdered();
            return;
        }

        // From here on we know whose price this replaces. If we cannot use the new one, the old one is dead too.
        if (!hasValidLevels(quote)) {
            counters.badLevel.incrementOrdered();
            withdraw(slot, feed);
            return;
        }
        if (!cleanser.accept(quote)) {
            counters.notClean.incrementOrdered();
            withdraw(slot, feed);
            return;
        }

        counters.accepted.incrementOrdered();
        if (!quotes.update(slot, feed, quote) && quote.levelCount > 0) {
            counters.tooSmall.incrementOrdered();
        }
        if (!dirty.mark(slot)) {
            counters.conflated.incrementOrdered();
        }
    }

    private void withdraw(int slot, int feed) {
        if (quotes.withdraw(slot, feed, quote.lpId)) {
            counters.withdrawn.incrementOrdered();
            dirty.mark(slot);
        }
    }

    private int priceNext() {
        int slot = dirty.take();
        if (slot == DirtyPairs.NONE) {
            return 0;
        }
        aggregator.aggregate(quotes, slot, book);
        book.pairId = shard.pairIdOf(slot);
        // If this throws, the pair has already been taken, so a pricing bug in one pair cannot hold up the others.
        if (bookHandler.onBook(book)) {
            counters.booksTaken.incrementOrdered();
            return 1;
        }
        // It goes to the back of the queue, and is rebuilt when its turn comes, so what is sent is never out of date.
        counters.booksRefused.incrementOrdered();
        dirty.mark(slot);
        return 0;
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
        return "pricing";
    }
}
