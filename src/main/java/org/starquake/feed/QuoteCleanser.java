package org.starquake.feed;

import org.starquake.codec.LadderQuote;

/**
 * Turns away a quote that cannot be a price at all, whatever the market is doing. It keeps no history: a price that is
 * possible but far from where it was is let through, because one source cannot tell a bad tick from a market that jumped.
 * Comparing sources can, and that belongs after aggregation, where all of them are in view.
 */
final class QuoteCleanser {
    private QuoteCleanser() {
    }

    /** A quote with no levels is always {@link CleanseResult#OK}: the source is withdrawing its price. */
    static CleanseResult check(LadderQuote quote) {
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
        }
        return CleanseResult.OK;
    }
}
