package org.starquake.feed;

import org.starquake.codec.LadderQuote;

/**
 * Decides whether a quote is believable, knowing only its own source: what it says, and what it said before. Rules that
 * compare sources with each other belong after aggregation, where all of them are in view.
 *
 * <p>It must see every quote, so it runs before anything is conflated. Not thread safe. Allocates nothing after
 * construction.
 */
public final class QuoteCleanser {
    static final int BPS = 10_000;
    private static final long NONE = 0;

    private final CleanseRules rules;

    // Indexed by source. The mid is that of the smallest size, the one with the tightest price.
    private final long[] lastGoodMids;
    // After a spike: where the source says the market is now, and how many quotes in a row have said so.
    private final long[] newMids;
    private final int[] agreeing;

    public QuoteCleanser(int sourceCount, CleanseRules rules) {
        this.rules = rules;
        lastGoodMids = new long[sourceCount];
        newMids = new long[sourceCount];
        agreeing = new int[sourceCount];
    }

    /** A quote with no levels is always {@link CleanseResult#OK}: the source is withdrawing its price. */
    public CleanseResult check(int source, LadderQuote quote) {
        if (quote.levelCount == 0) {
            return CleanseResult.OK;
        }
        int smallest = 0;
        for (int i = 0; i < quote.levelCount; i++) {
            if (quote.volumes[i] <= 0) {
                return CleanseResult.BAD_SIZE;
            }
            if (quote.bids[i] <= 0 || quote.asks[i] <= 0) {
                return CleanseResult.BAD_PRICE;
            }
            if (quote.bids[i] > quote.asks[i]) {
                return CleanseResult.CROSSED;
            }
            if (quote.volumes[i] < quote.volumes[smallest]) {
                smallest = i;
            }
        }
        // The sum of two positive longs can overflow the sign bit but no further, which an unsigned shift undoes.
        long mid = (quote.bids[smallest] + quote.asks[smallest]) >>> 1;
        return checkMove(source, quote, mid);
    }

    private CleanseResult checkMove(int source, LadderQuote quote, long mid) {
        // With nothing to compare a first quote with, it must at least agree with itself.
        long expected = lastGoodMids[source] == NONE ? mid : lastGoodMids[source];
        if (isNear(quote, expected)) {
            return accept(source, mid);
        }

        // Markets do jump. Rejecting everything far from the last good price would shut the source out for good, so a new
        // price is believed once enough quotes in a row agree on it.
        boolean agrees = agreeing[source] > 0 && isNear(quote, newMids[source]);
        agreeing[source] = agrees ? agreeing[source] + 1 : 1;
        newMids[source] = mid;
        if (agreeing[source] >= rules.quotesToBelieveIt() && isNear(quote, mid)) {
            return accept(source, mid);
        }
        return CleanseResult.SPIKE;
    }

    private CleanseResult accept(int source, long mid) {
        lastGoodMids[source] = mid;
        agreeing[source] = 0;
        return CleanseResult.OK;
    }

    /** Every level on both sides, so one wrong price in a large size is caught as well. */
    private boolean isNear(LadderQuote quote, long mid) {
        // mid * bps / BPS, split so that it cannot overflow.
        long limit = mid / BPS * rules.maxMoveBps() + mid % BPS * rules.maxMoveBps() / BPS;
        for (int i = 0; i < quote.levelCount; i++) {
            if (Math.abs(quote.bids[i] - mid) > limit || Math.abs(quote.asks[i] - mid) > limit) {
                return false;
            }
        }
        return true;
    }
}
