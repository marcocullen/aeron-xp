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
import org.starquake.config.ProductConfigs;
import org.starquake.config.TierConfig;
import org.starquake.observe.EngineObserver;
import org.starquake.refdata.ClientTier;
import org.starquake.refdata.PairRegistry;
import org.starquake.refdata.StandardBands;
import org.starquake.sbe.InstrumentType;

/**
 * A whole pricing instance on one thread. Each duty cycle takes in all the feeds have, then what the desk has changed,
 * then prices one pair: the book once, and from it each tier in turn. While a pair is being priced, new quotes wait in
 * Aeron's buffers, and the next cycle folds them into the latest price per pair. The busier it gets, the more it
 * conflates.
 *
 * <p>A pair is priced because its quotes changed, or because the time has come to let go of a price that was held back
 * for one of its tiers. When both kinds wait they take turns, so neither can keep the other waiting however many there
 * are. Within a kind, the pair that has waited longest goes first.
 *
 * <p>A cell is one pair for one tier. The cells of a pair lie next to each other.
 *
 * <p>A feed is known by its position in the subscriptions, so keep their order the same for a replay.
 */
public final class PricingAgent implements Agent {
    /** Per feed and round, so that the feeds take turns however busy one of them is. */
    static final int FRAGMENT_LIMIT = 32;
    /**
     * Rounds of polls before a pair is priced. What is sent should hold the newest quotes, so a backlog is read first.
     * With no bound, feeds faster than us would never let a price go. The bound is per feed: a busy one cannot use up
     * another's.
     */
    static final int MAX_ROUNDS = 8;

    private final Subscription[] subscriptions;
    // One per subscription, so that a fragment knows which feed it came from.
    private final FragmentHandler[] handlers;
    private final int maxLpId;
    private final ShardConfig shard;
    private final LatestQuotes quotes;
    private final Aggregator aggregator;
    private final ProductConfigs configs;
    private final ProductConfigs.ChangeListener onConfigChanged = this::onConfigChanged;
    /** By tier id. */
    private final QuotePublisher[] publishers;
    /** By slot. */
    private final long[] tickUnits;
    private final NanoClock clock;
    /** For times that only the observer wants. */
    private final NanoClock stageClock;
    private final EngineObserver observer;
    private final PricingCounters counters;

    private final DirtyPairs dirty;
    private final ReleaseTimes releases;
    private final TierThrottle throttle;
    private final UnpricedTimes unpriced;
    private final VendorQuoteCodec codec = new VendorQuoteCodec();
    private final LadderQuote quote = new LadderQuote();
    private final CompositeBook book;
    private final ClientQuote clientQuote = new ClientQuote();

    private boolean releasesGoFirst;

    // How the tiers of the pair being priced have fared so far.
    private int sentCount;
    private int refusedCount;
    /** Attempts, sent or refused, that a quote was the reason for. */
    private int causedByQuoteCount;

    /** @param bands the sizes we price, ascending. A tier's configuration has a markup for each */
    public PricingAgent(ShardConfig shard, PairRegistry pairs, int maxLpId, long[] bands, PricingSteps steps,
                        NanoClock clock, EngineObserver observer, PricingCounters counters,
                        Subscription... subscriptions) {
        if (bands.length > StandardBands.COUNT) {
            throw new IllegalArgumentException("more bands than a tier has markups for: " + bands.length);
        }
        this.shard = shard;
        this.maxLpId = maxLpId;
        this.aggregator = steps.aggregator();
        this.configs = steps.configs();
        this.publishers = steps.publishers().toArray(new QuotePublisher[0]);
        this.tickUnits = tickUnits(shard, pairs);
        this.clock = clock;
        // With nobody to tell, do not pay for reading the time.
        this.stageClock = observer == EngineObserver.NONE ? () -> 0 : clock;
        this.observer = observer;
        this.counters = counters;
        this.quotes = new LatestQuotes(shard.slotCount(), subscriptions.length, maxLpId, bands);
        this.book = new CompositeBook(bands);
        this.dirty = new DirtyPairs(shard.slotCount());
        int cellCount = shard.slotCount() * ClientTier.COUNT;
        this.releases = new ReleaseTimes(shard.slotCount());
        this.throttle = new TierThrottle(cellCount);
        this.unpriced = new UnpricedTimes(shard.slotCount(), cellCount);
        this.subscriptions = subscriptions.clone();
        this.handlers = new FragmentHandler[subscriptions.length];
        for (int i = 0; i < handlers.length; i++) {
            int feed = i;
            handlers[i] = (buffer, offset, length, header) -> onQuote(feed, buffer, offset, length);
        }
    }

    private static long[] tickUnits(ShardConfig shard, PairRegistry pairs) {
        long[] units = new long[shard.slotCount()];
        for (int slot = 0; slot < units.length; slot++) {
            int pairId = shard.pairIdOf(slot);
            if (pairId > pairs.maxPairId()) {
                throw new IllegalArgumentException("unknown pair id: " + pairId);
            }
            units[slot] = pairs.tickUnits(pairId);
        }
        return units;
    }

    @Override
    public int doWork() {
        int read = pollFeeds();
        int work = read + configs.applyChanges(onConfigChanged);
        // One pair, then back to the feeds: pricing every waiting pair first could leave them unread long enough to
        // fill the receive window, and the later pairs would be priced from older quotes.
        return work + priceNext();
    }

    /**
     * Reads until there is nothing left, or the bound is reached.
     *
     * <p>A poll stops at the end of an Aeron term. So fewer than the limit does not mean that nothing is left, and nor
     * does none at all: a term may end in padding, and a poll that finds only that returns 0. It is past the padding
     * then, so two empty rounds in a row do mean it.
     *
     * @return how many quotes were read
     */
    private int pollFeeds() {
        int total = 0;
        int emptyRounds = 0;
        for (int round = 0; round < MAX_ROUNDS && emptyRounds < 2; round++) {
            int read = 0;
            for (int feed = 0; feed < subscriptions.length; feed++) {
                read += subscriptions[feed].poll(handlers[feed], FRAGMENT_LIMIT);
            }
            emptyRounds = read == 0 ? emptyRounds + 1 : 0;
            total += read;
        }
        if (emptyRounds == 0) {
            counters.readBoundReached.incrementOrdered();
        }
        return total;
    }

    private void onConfigChanged(TierConfig config) {
        int slot = shard.slotOf(config.pairId);
        if (slot != ShardConfig.NOT_OWNED) {
            throttle.onConfigChanged(cell(slot, config.tierId));
            releases.scheduleBy(slot, clock.nanoTime());
        }
    }

    private void onQuote(int feed, DirectBuffer buffer, int offset, int length) {
        long read = stageClock.nanoTime();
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
        long stored = stageClock.nanoTime();
        unpriced.onBookDue(slot, stored);
        for (int cell = cell(slot, 0); cell < cell(slot + 1, 0); cell++) {
            throttle.onQuoteChanged(cell);
            unpriced.onQuote(cell, quote.receiveTimeNanos, quote.sourceTimeNanos);
        }
        observer.onQuoteStored(quote.sendTimeNanos, read, stored);
        return dirty.mark(slot);
    }

    private int priceNext() {
        int slot = releases.mostOverdue(clock.nanoTime());
        boolean hasNewQuotes;
        if (slot != ReleaseTimes.NONE && (releasesGoFirst || dirty.isEmpty())) {
            releasesGoFirst = false;
            hasNewQuotes = dirty.clear(slot);
        } else {
            releasesGoFirst = true;
            slot = dirty.take();
            if (slot == DirtyPairs.NONE) {
                return 0;
            }
            hasNewQuotes = true;
        }
        price(slot, hasNewQuotes);
        // A refusal is no progress, so the thread may rest before it tries again.
        return sentCount == 0 && refusedCount > 0 ? 0 : 1;
    }

    private void price(int slot, boolean hasNewQuotes) {
        long taken = clock.nanoTime();
        boolean released = releases.isDue(slot, taken);
        long releaseTime = releases.time(slot);
        // If a step throws, this pair has already given up its turn, so a bug in one cannot hold up the others.
        releases.schedule(slot, taken + TierThrottle.REFRESH_NANOS);

        book.pairId = shard.pairIdOf(slot);
        aggregator.aggregate(quotes, slot, book);
        // One time for every tier, so what is sent depends on the book and the time, and not on how fast we are.
        long now = clock.nanoTime();
        priceTiers(slot, now, hasNewQuotes);

        if (sentCount > 0) {
            countBands();
        }
        if (released && causedByQuoteCount > 0) {
            unpriced.onBookDue(slot, releaseTime);
        }
        boolean allRefused = sentCount == 0 && refusedCount > 0;
        if (unpriced.isBookDue(slot) && !allRefused) {
            observer.onBookBuilt(unpriced.bookDueSince(slot), taken, now);
            unpriced.onBookReported(slot);
        }
    }

    private void priceTiers(int slot, long now, boolean hasNewQuotes) {
        sentCount = 0;
        refusedCount = 0;
        causedByQuoteCount = 0;
        long doubleMid = doubleMid();
        long started = now;
        boolean isConfigured = false;
        long nextVisit = 0;
        // From the fastest tier to the slowest, and then House, with id 0: nobody trades on that one.
        for (int i = 1; i <= ClientTier.COUNT; i++) {
            int tierId = i % ClientTier.COUNT;
            TierConfig config = configs.get(book.pairId, tierId);
            if (config != null) {
                int cell = cell(slot, tierId);
                started = priceTier(cell, config, tickUnits[slot], doubleMid, now, started, hasNewQuotes);
                long next = throttle.nextVisit(cell);
                nextVisit = isConfigured && nextVisit - next < 0 ? nextVisit : next;
                isConfigured = true;
            } else {
                unpriced.onNotSent(cell(slot, tierId), now);
            }
        }
        if (isConfigured) {
            releases.schedule(slot, nextVisit);
        } else {
            releases.cancel(slot);
        }
    }

    /**
     * @param started when work on this tier began, for the observer
     * @return when work on it ended. The time is read only if it was sent a price: for one that is held, the work is
     *         shorter than the clock can tell
     */
    private long priceTier(int cell, TierConfig config, long tick, long doubleMid, long now, long started,
                           boolean hasNewQuotes) {
        // Priced first, because whether a band would disappear is part of the decision.
        int bands = TierPricer.price(book, config, tick, clientQuote);
        SendReason reason = throttle.decide(cell, config, doubleMid, bands, now);
        if (reason == null) {
            if (throttle.isHolding(cell)) {
                unpriced.onHeld(cell, now);
                // The turn may have been another tier's. Then this one was counted when the quote came.
                if (hasNewQuotes) {
                    counters.held[config.tierId].incrementOrdered();
                }
            } else if (!throttle.isRetryPending(cell)) {
                unpriced.onNotSent(cell, now);
            }
            return started;
        }

        boolean causedByQuote = reason != SendReason.CONFIG && reason != SendReason.REFRESH;
        if (causedByQuote) {
            causedByQuoteCount++;
        }
        clientQuote.pairId = config.pairId;
        clientQuote.tierId = config.tierId;
        clientQuote.configRevision = config.revision;
        clientQuote.sendReason = reason.id;
        clientQuote.newestReceiveTimeNanos = unpriced.newestReceived(cell);
        clientQuote.newestSourceTimeNanos = unpriced.newestSource(cell);
        clientQuote.heldNanos = unpriced.onReleased(cell, throttle.freeSince(cell, config, reason, now), now);
        // Earlier, smaller changes may have been held, but a move that breaks out the first time we see it was not. How
        // fast it goes is what matters most about a breakout.
        boolean atOnce = reason == SendReason.BREAKOUT && hasNewQuotes && !throttle.hadSeenMove(cell);
        long priced = stageClock.nanoTime();
        if (!publishers[config.tierId].publish(clientQuote)) {
            refusedCount++;
            counters.booksRefused.incrementOrdered();
            throttle.onRefused(cell, now);
            unpriced.onRefused(cell);
            if (atOnce) {
                // It should have gone now. Whenever it does, and with whatever newer quotes, it has waited since.
                unpriced.holdFrom(cell, now);
            }
            return priced;
        }
        long sent = stageClock.nanoTime();
        if (causedByQuote) {
            long heldSince = atOnce ? EngineObserver.NOT_HELD : unpriced.heldSince(cell);
            observer.onPriceSent(unpriced.newestReceived(cell), unpriced.oldestReceived(cell), heldSince, started,
                    priced, sent);
        }
        throttle.onSent(cell, config, reason, doubleMid, bands, now);
        unpriced.onPriceSent(cell);
        sentCount++;
        countSent(config.tierId, reason);
        return sent;
    }

    /** Twice the mid of the smallest band with a price, so that it is whole, or {@link TierThrottle#NO_MID}. */
    private long doubleMid() {
        for (int band = 0; band < book.bandCount; band++) {
            if (book.hasPrice(band)) {
                return book.bids[band] + book.asks[band];
            }
        }
        return TierThrottle.NO_MID;
    }

    private static int cell(int slot, int tierId) {
        return slot * ClientTier.COUNT + tierId;
    }

    private void countSent(int tierId, SendReason reason) {
        counters.booksTaken.incrementOrdered();
        counters.sent[tierId].incrementOrdered();
        if (reason == SendReason.BREAKOUT) {
            counters.breakouts[tierId].incrementOrdered();
        }
        if (clientQuote.bandCount == 0) {
            counters.emptyQuotes.incrementOrdered();
        }
    }

    private void countBands() {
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
