package org.starquake.feed;

import org.junit.jupiter.api.Test;
import org.starquake.codec.LadderQuote;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class QuoteCleanserTest {
    // 1% either way, and three quotes must agree on a new price.
    private final QuoteCleanser cleanser = new QuoteCleanser(2, new CleanseRules(100, 3));

    @Test
    void acceptsAWithdrawal() {
        assertEquals(CleanseResult.OK, cleanser.check(0, new LadderQuote()));
    }

    @Test
    void rejectsWhatNoQuoteCanMean() {
        assertEquals(CleanseResult.BAD_SIZE, check(level(0, 9_999, 10_001)));
        assertEquals(CleanseResult.BAD_PRICE, check(level(1, 0, 10_001)));
        assertEquals(CleanseResult.BAD_PRICE, check(level(1, 9_999, -1)));
        assertEquals(CleanseResult.CROSSED, check(level(1, 10_001, 10_000)));
        assertEquals(CleanseResult.CROSSED, check(level(1, 9_999, 10_001), level(5, 10_002, 10_001)));
        assertEquals(CleanseResult.OK, check(level(1, 10_000, 10_000)), "no spread is tight, not crossed");
    }

    @Test
    void rejectsASpikeAndCarriesOnFromTheLastGoodPrice() {
        assertEquals(CleanseResult.OK, check(around(10_000)));
        assertEquals(CleanseResult.SPIKE, check(around(11_000)));
        assertEquals(CleanseResult.OK, check(around(10_050)));
        // The limit moves with the price: this is 1.4% from the first quote and 0.9% from the last.
        assertEquals(CleanseResult.OK, check(around(10_140)));
    }

    @Test
    void believesANewPriceOnceEnoughQuotesInARowAgree() {
        check(around(10_000));

        assertEquals(CleanseResult.SPIKE, check(around(11_000)));
        assertEquals(CleanseResult.SPIKE, check(around(11_010)));
        assertEquals(CleanseResult.OK, check(around(11_020)));
        assertEquals(CleanseResult.OK, check(around(11_000)));
        assertEquals(CleanseResult.SPIKE, check(around(10_000)));
    }

    @Test
    void startsCountingAgainWhenTheQuotesDoNotAgree() {
        check(around(10_000));

        assertEquals(CleanseResult.SPIKE, check(around(11_000)));
        assertEquals(CleanseResult.SPIKE, check(around(12_000)));
        assertEquals(CleanseResult.SPIKE, check(around(12_000)));
        // A good quote in between forgets the new price.
        assertEquals(CleanseResult.OK, check(around(10_000)));
        assertEquals(CleanseResult.SPIKE, check(around(12_000)));
        assertEquals(CleanseResult.SPIKE, check(around(12_000)));
        assertEquals(CleanseResult.OK, check(around(12_000)));
    }

    @Test
    void neverBelievesALadderThatDisagreesWithItself() {
        // The 5 level is ten times too high, from the very first quote and every time after it.
        for (int i = 0; i < 10; i++) {
            assertEquals(CleanseResult.SPIKE, check(level(1, 9_999, 10_001), level(5, 99_980, 100_020)));
        }
        assertEquals(CleanseResult.OK, check(around(10_000)));
    }

    @Test
    void takesTheMidFromTheSmallestSizeWhateverTheOrder() {
        assertEquals(CleanseResult.OK, check(level(5, 9_910, 10_090), level(1, 9_999, 10_001)));
        assertEquals(CleanseResult.OK, check(around(10_090)));
    }

    @Test
    void judgesEachSourceByItsOwnPast() {
        assertEquals(CleanseResult.OK, cleanser.check(0, quote(around(10_000))));
        assertEquals(CleanseResult.OK, cleanser.check(1, quote(around(20_000))));
        assertEquals(CleanseResult.SPIKE, cleanser.check(0, quote(around(20_000))));
    }

    @Test
    void holdsForTheLargestAndTheSmallestPrices() {
        long max = Long.MAX_VALUE;
        assertEquals(CleanseResult.OK, cleanser.check(0, quote(level(1, max - 10, max))));
        assertEquals(CleanseResult.OK, cleanser.check(0, quote(level(1, max - 12, max - 2))));
        assertEquals(CleanseResult.SPIKE, cleanser.check(0, quote(level(1, 1, 2))));

        assertEquals(CleanseResult.OK, cleanser.check(1, quote(level(1, 400, 402))));
        assertEquals(CleanseResult.OK, cleanser.check(1, quote(level(1, 401, 403))));
        assertEquals(CleanseResult.SPIKE, cleanser.check(1, quote(level(1, 410, 412))));
    }

    @Test
    void rejectsRulesThatMakeNoSense() {
        assertThrows(IllegalArgumentException.class, () -> new CleanseRules(0, 3));
        assertThrows(IllegalArgumentException.class, () -> new CleanseRules(10_001, 3));
        assertThrows(IllegalArgumentException.class, () -> new CleanseRules(50, 0));
    }

    private CleanseResult check(long[]... levels) {
        return cleanser.check(0, quote(levels));
    }

    private static LadderQuote quote(long[]... levels) {
        LadderQuote quote = new LadderQuote();
        quote.levelCount = levels.length;
        for (int i = 0; i < levels.length; i++) {
            quote.volumes[i] = levels[i][0];
            quote.bids[i] = levels[i][1];
            quote.asks[i] = levels[i][2];
        }
        return quote;
    }

    private static long[] around(long mid) {
        return level(1, mid - 1, mid + 1);
    }

    private static long[] level(long size, long bid, long ask) {
        return new long[] {size, bid, ask};
    }
}
