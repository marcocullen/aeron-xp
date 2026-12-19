package org.starquake.feed;

import org.junit.jupiter.api.Test;
import org.starquake.codec.LadderQuote;

import static org.junit.jupiter.api.Assertions.assertEquals;

class QuoteCleanserTest {
    @Test
    void acceptsAWithdrawal() {
        assertEquals(CleanseResult.OK, check());
    }

    @Test
    void acceptsAnythingThatCouldBeAPrice() {
        assertEquals(CleanseResult.OK, check(level(1, 9_999, 10_001), level(5, 9_998, 10_002)));
        assertEquals(CleanseResult.OK, check(level(1, 10_000, 10_000)), "no spread is tight, not crossed");
        assertEquals(CleanseResult.OK, check(level(1, 9_999, 10_001), level(50, 5_000, 15_000)), "wide is not wrong");
    }

    @Test
    void rejectsWhatNoQuoteCanMean() {
        assertEquals(CleanseResult.BAD_SIZE, check(level(0, 9_999, 10_001)));
        assertEquals(CleanseResult.BAD_PRICE, check(level(1, 0, 10_001)));
        assertEquals(CleanseResult.BAD_PRICE, check(level(1, 9_999, -1)));
        assertEquals(CleanseResult.CROSSED, check(level(1, 10_001, 10_000)));
        assertEquals(CleanseResult.CROSSED, check(level(1, 9_999, 10_001), level(5, 10_002, 10_001)));
    }

    private static CleanseResult check(long[]... levels) {
        LadderQuote quote = new LadderQuote();
        quote.levelCount = levels.length;
        for (int i = 0; i < levels.length; i++) {
            quote.volumes[i] = levels[i][0];
            quote.bids[i] = levels[i][1];
            quote.asks[i] = levels[i][2];
        }
        return QuoteCleanser.check(quote);
    }

    private static long[] level(long size, long bid, long ask) {
        return new long[] {size, bid, ask};
    }
}
