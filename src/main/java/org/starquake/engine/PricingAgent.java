package org.starquake.engine;

import io.aeron.Subscription;
import io.aeron.logbuffer.FragmentHandler;
import org.agrona.DirectBuffer;
import org.agrona.concurrent.Agent;
import org.agrona.concurrent.NanoClock;
import org.starquake.codec.ClientQuote;
import org.starquake.codec.DecodeResult;
import org.starquake.codec.LadderQuote;
import org.starquake.codec.SendReason;
import org.starquake.codec.VendorQuoteCodec;
import org.starquake.observe.EngineObserver;
import org.starquake.refdata.ClientTier;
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
    private final LatestQuotes quotes;
    private final PricingSteps steps;
    private final NanoClock clock;
    private final EngineObserver observer;
    private final PricingCounters counters;

    private final DirtyPairs dirty;
    private final UnpricedTimes unpriced;
    private final VendorQuoteCodec codec = new VendorQuoteCodec();
    private final LadderQuote quote = new LadderQuote();
    private final CompositeBook book;
    private final ClientQuote clientQuote = new ClientQuote();

    /**
     * @param bands the sizes we price, ascending
     * @param clock only read for the observer
     */
    public PricingAgent(ShardConfig shard, int maxLpId, long[] bands, PricingSteps steps, NanoClock clock,
                        EngineObserver observer, PricingCounters counters, Subscription... subscriptions) {
        if (bands.length > ClientQuote.MAX_BANDS) {
            throw new IllegalArgumentException("more bands than a client quote can hold: " + bands.length);
        }
        this.shard = shard;
        this.maxLpId = maxLpId;
        this.steps = steps;
        // With nobody to tell, do not pay for reading the time.
        this.clock = observer == EngineObserver.NONE ? () -> 0 : clock;
        this.observer = observer;
        this.counters = counters;
        this.quotes = new LatestQuotes(shard.slotCount(), subscriptions.length, maxLpId, bands);
        this.book = new CompositeBook(bands);
        this.dirty = new DirtyPairs(shard.slotCount());
        // One price for everyone, until there are tiers.
        this.clientQuote.tierId = ClientTier.PLATINUM.id;
        this.clientQuote.sendReason = SendReason.INTERVAL.id;
        this.unpriced = new UnpricedTimes(shard.slotCount());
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
        long read = clock.nanoTime();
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

        // The feed handler has turned away what cannot be a price. This only protects LatestQuotes, where zero means no
        // price. We know whose price this replaces, so if we cannot use the new one, the old one is dead too.
        if (!hasValidLevels(quote)) {
            counters.badLevel.incrementOrdered();
            withdraw(slot, feed, read);
            return;
        }

        counters.accepted.incrementOrdered();
        if (quote.levelCount == 0) {
            withdraw(slot, feed, read);
            return;
        }
        if (!quotes.update(slot, feed, quote)) {
            counters.tooSmall.incrementOrdered();
        }
        if (!markChanged(slot, read)) {
            counters.conflated.incrementOrdered();
        }
    }

    private void withdraw(int slot, int feed, long read) {
        if (quotes.withdraw(slot, feed, quote.lpId)) {
            counters.withdrawn.incrementOrdered();
            markChanged(slot, read);
        }
    }

    /**
     * Call once the quote has changed what is stored. A withdrawal changes the client's price too, so it is timed like
     * any other quote. One that had nothing to remove is not: no price will ever come of it.
     *
     * @return false if the pair was already waiting to be priced
     */
    private boolean markChanged(int slot, long read) {
        long stored = clock.nanoTime();
        unpriced.add(slot, quote.receiveTimeNanos, stored);
        observer.onQuoteStored(quote.sendTimeNanos, read, stored);
        return dirty.mark(slot);
    }

    private int priceNext() {
        int slot = dirty.take();
        if (slot == DirtyPairs.NONE) {
            return 0;
        }
        // If a step throws, the pair has already been taken, so a pricing bug in one pair cannot hold up the others.
        long taken = clock.nanoTime();
        book.pairId = shard.pairIdOf(slot);
        steps.aggregator().aggregate(quotes, slot, book);
        long aggregated = clock.nanoTime();
        clientQuote.pairId = book.pairId;
        clientQuote.newestReceiveTimeNanos = unpriced.newestReceived(slot);
        steps.pricer().price(book, clientQuote);
        long priced = clock.nanoTime();
        if (!steps.publisher().publish(clientQuote)) {
            // It goes to the back of the queue, and is rebuilt when its turn comes, so what is sent is never out of date.
            counters.booksRefused.incrementOrdered();
            dirty.mark(slot);
            return 0;
        }
        long sent = clock.nanoTime();
        observer.onBookBuilt(unpriced.dirtySince(slot), taken, aggregated);
        observer.onPriceSent(unpriced.newestReceived(slot), unpriced.oldestReceived(slot), EngineObserver.NOT_HELD,
                aggregated, priced, sent);
        unpriced.onPriceSent(slot);
        countSent();
        return 1;
    }

    private void countSent() {
        counters.booksTaken.incrementOrdered();
        if (clientQuote.bandCount == 0) {
            counters.emptyQuotes.incrementOrdered();
        }
        for (int band = 0; band < book.bandCount; band++) {
            if (!book.hasPrice(band)) {
                counters.bandsMissing.incrementOrdered();
            } else if (book.isCrossed(band)) {
                counters.bandsCrossed.incrementOrdered();
            }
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
        return "pricing";
    }
}
