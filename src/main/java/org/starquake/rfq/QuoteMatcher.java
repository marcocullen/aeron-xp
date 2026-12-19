package org.starquake.rfq;

import org.starquake.codec.ClientQuote;
import org.starquake.config.ClientRecord;
import org.starquake.config.Overlay;
import org.starquake.refdata.CurrencyCode;
import org.starquake.refdata.PairRegistry;

/**
 * Finds the best matches for a request in the last quotes of the client's tier, with the client's overlay applied. The rules
 * are in docs/RFQ.md, "How matches are found".
 *
 * <p>It looks at every band of every pair asked for, at most 28 pairs with a few bands each, and keeps the best in the arrays
 * of the answer itself, sorted. Not thread safe.
 */
public final class QuoteMatcher implements PriceBoard {
    /** The engine repeats every price within a second. One not heard for this long is not used. */
    static final long SILENT_NANOS = 2_500_000_000L;
    private static final long NANOS_PER_MILLI = 1_000_000;
    /** Thousandths of a basis point in 1, twice, because the sum of bid and ask is twice the mid. */
    private static final long TWICE_MILLI_BPS = 2 * 10_000_000L;

    private final PairRegistry pairs;
    private final LastQuotes quotes;

    /** @throws IllegalArgumentException if there are more pairs than a client's record can have settings for */
    public QuoteMatcher(PairRegistry pairs) {
        if (pairs.maxPairId() > ClientRecord.MAX_PAIRS) {
            throw new IllegalArgumentException("too many pairs: " + pairs.maxPairId());
        }
        this.pairs = pairs;
        quotes = new LastQuotes(pairs.maxPairId());
    }

    /**
     * {@inheritDoc}
     *
     * <p>A band whose prices cannot be right is left out, see {@link LastQuotes}. If that leaves none, the price is removed,
     * and the quote counts as kept: it is the newest there is, and the one before it no longer holds.
     */
    @Override
    public boolean onQuote(int tierId, int publisher, ClientQuote quote, long now) {
        return quotes.store(tierId, publisher, quote, now);
    }

    @Override
    public void onPublisherLost(int tierId, int publisher) {
        quotes.removeFrom(tierId, publisher);
    }

    @Override
    public void answer(RfqRequest request, ClientRecord client, long now, RfqAnswer into) {
        into.matchCount = 0;
        // How far the candidate that came furthest got: the filter that stopped it. All that were left at that point were
        // stopped by it, so it is the first filter that left nothing. NONE: there was no candidate.
        int furthest = RfqReason.NONE.id;
        if (LastQuotes.isClientTier(client.tierId)) {
            boolean anyPair = request.pairId == RfqRequest.ANY_PAIR;
            int lastPairId = anyPair ? pairs.maxPairId() : request.pairId;
            for (int pairId = anyPair ? 1 : request.pairId; pairId <= lastPairId; pairId++) {
                if (request.baseCurrency == CurrencyCode.NONE || request.baseCurrency == pairs.baseCurrency(pairId)) {
                    furthest = Math.max(furthest, matchPair(pairId, request, client, now, into));
                }
            }
        }
        if (into.matchCount > 0) {
            into.status = RfqStatus.QUOTED.id;
            into.reason = RfqReason.NONE.id;
            addQuoteFields(client.tierId, into);
        } else {
            into.status = furthest == RfqReason.NONE.id ? RfqStatus.NO_PRICE.id : RfqStatus.NO_MATCH.id;
            into.reason = furthest;
        }
    }

    /** @return the filter that the pair's candidates got to, if none passed them all. {@code NONE} if there are none */
    private int matchPair(int pairId, RfqRequest request, ClientRecord client, long now, RfqAnswer into) {
        int cell = quotes.cell(client.tierId, pairId);
        int bandCount = quotes.bandCounts[cell];
        long age = now - quotes.storeTimes[cell];
        Overlay overlay = client.overlay(pairId);
        if (bandCount == 0 || age >= SILENT_NANOS || !overlay.enabled) {
            return RfqReason.NONE.id;
        }
        boolean overLimit = request.amount > overlay.maxAmount;
        boolean tooOld = request.maxQuoteAgeMillis != 0 && age > request.maxQuoteAgeMillis * NANOS_PER_MILLI;
        long tickUnits = pairs.tickUnits(pairId);
        int first = LastQuotes.firstBand(cell);
        int furthest = RfqReason.NONE.id;
        for (int band = first; band < first + bandCount; band++) {
            long bid = ClientPrice.bid(quotes.bids[band], quotes.asks[band], overlay, tickUnits);
            if (bid <= 0) {
                continue;
            }
            long ask = ClientPrice.ask(quotes.bids[band], quotes.asks[band], overlay, tickUnits);
            long volume = quotes.volumes[band];
            RfqReason stoppedBy;
            if (volume < request.amount) {
                stoppedBy = RfqReason.AMOUNT;
            } else if (overLimit) {
                stoppedBy = RfqReason.CLIENT;
            } else if (tooOld) {
                stoppedBy = RfqReason.AGE;
            } else if (isTooWide(bid, ask, request.maxSpreadMilliBps)) {
                stoppedBy = RfqReason.SPREAD;
            } else {
                insert(pairId, volume, bid, ask, request.maxResults, into);
                continue;
            }
            furthest = Math.max(furthest, stoppedBy.id);
        }
        return furthest;
    }

    private static boolean isTooWide(long bid, long ask, int maxSpreadMilliBps) {
        // spread / mid > limit / 10,000,000, without the divisions.
        return maxSpreadMilliBps != 0
                && compareProducts(ask - bid, TWICE_MILLI_BPS, bid + ask, maxSpreadMilliBps) > 0;
    }

    /** Puts it in its place among the best so far, if it is one of them. */
    private static void insert(int pairId, long volume, long bid, long ask, int maxResults, RfqAnswer into) {
        int at = into.matchCount;
        // Pairs come in the order of their ids, so on a tie the one that was there first stays in front.
        while (at > 0 && isBetter(volume, bid, ask, into, at - 1)) {
            at--;
        }
        if (at == maxResults) {
            return;
        }
        // If it is full, the last one drops out.
        int last = Math.min(into.matchCount, maxResults - 1);
        for (int i = last; i > at; i--) {
            into.pairIds[i] = into.pairIds[i - 1];
            into.volumes[i] = into.volumes[i - 1];
            into.bids[i] = into.bids[i - 1];
            into.asks[i] = into.asks[i - 1];
        }
        into.pairIds[at] = pairId;
        into.volumes[at] = volume;
        into.bids[at] = bid;
        into.asks[at] = ask;
        into.matchCount = last + 1;
    }

    private static boolean isBetter(long volume, long bid, long ask, RfqAnswer other, int match) {
        // Half the spread over the mid is (ask - bid) / (ask + bid). Two of those compare by multiplying crosswise.
        long otherBid = other.bids[match];
        long otherAsk = other.asks[match];
        int cost = compareProducts(ask - bid, otherAsk + otherBid, otherAsk - otherBid, ask + bid);
        return cost < 0 || cost == 0 && volume < other.volumes[match];
    }

    /** Compares {@code a * b} with {@code c * d} in 128 bits. None of them may be negative. */
    private static int compareProducts(long a, long b, long c, long d) {
        int high = Long.compare(Math.multiplyHigh(a, b), Math.multiplyHigh(c, d));
        return high != 0 ? high : Long.compareUnsigned(a * b, c * d);
    }

    /** Only for those that made it, so that sorting moves less. */
    private void addQuoteFields(int tierId, RfqAnswer into) {
        for (int i = 0; i < into.matchCount; i++) {
            int cell = quotes.cell(tierId, into.pairIds[i]);
            into.quoteSequences[i] = quotes.sequences[cell];
            into.configRevisions[i] = quotes.configRevisions[cell];
            into.newestSourceTimeNanos[i] = quotes.newestSourceTimes[cell];
            into.newestReceiveTimeNanos[i] = quotes.newestReceiveTimes[cell];
            into.quoteSendTimeNanos[i] = quotes.sendTimes[cell];
            into.storeTimeNanos[i] = quotes.storeTimes[cell];
            into.heldNanos[i] = quotes.heldNanos[cell];
        }
    }
}
