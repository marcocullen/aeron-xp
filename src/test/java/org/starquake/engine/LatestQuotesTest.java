package org.starquake.engine;

import org.junit.jupiter.api.Test;
import org.starquake.codec.LadderQuote;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.starquake.engine.Quotes.band;
import static org.starquake.engine.Quotes.quote;

class LatestQuotesTest {
    private static final String NONE = "none";

    private final LatestQuotes quotes = new LatestQuotes(2, 2, 3, 1, 3, 5);

    @Test
    void pricesEachBandFromTheSmallestLevelThatCoversIt() {
        assertTrue(quotes.update(0, 0, quote(1, 1, band(5, 98, 112), band(1, 99, 111))));
        assertTrue(quotes.update(0, 0, quote(1, 2, band(3, 100, 115))));

        assertPrices(0, 1, "99/111", "98/112", "98/112");
        assertPrices(0, 2, "100/115", "100/115", NONE);
    }

    @Test
    void replacesEverythingTheSourceHad() {
        LadderQuote second = quote(1, 1, band(1, 100, 110));
        second.quoteId = 42;
        quotes.update(0, 0, quote(1, 1, band(1, 105, 106), band(5, 104, 107)));
        quotes.update(0, 0, second);

        assertPrices(0, 1, "100/110", NONE, NONE);
        assertEquals(42, quotes.quoteId(0, 1));

        assertFalse(quotes.update(0, 0, quote(1, 1)));
        assertPrices(0, 1, NONE, NONE, NONE);
    }

    @Test
    void withdrawsOneSourceOfOnePair() {
        quotes.update(0, 0, quote(1, 1, band(1, 100, 110)));
        quotes.update(0, 1, quote(1, 1, band(1, 101, 111)));
        quotes.update(1, 0, quote(2, 1, band(1, 200, 210)));

        assertTrue(quotes.withdraw(0, 0, 1));
        assertFalse(quotes.withdraw(0, 0, 1));

        // LP 1 on feed 1 is source 5: four ids per feed, as id 0 is never used.
        assertPrices(0, 1, NONE, NONE, NONE);
        assertPrices(0, 5, "101/111", NONE, NONE);
        assertPrices(1, 1, "200/210", NONE, NONE);
        assertEquals(1, quotes.feedOf(5));
        assertEquals(1, quotes.lpIdOf(5));
    }

    /**
     * Review finding C1: the feed id on the wire does not take part in source identity. A source is the subscription
     * position and the LP id, so the same LP from two vendors that reach one subscription lands on one source, and the
     * second quote silently overwrites the first. The wire carries a feedId precisely to tell those apart, and nothing
     * in the engine reads it.
     */
    @Test
    void aDifferentFeedIdOnTheSameSubscriptionIsTheSameSource() {
        LadderQuote fromVendorOne = quote(1, 1, band(1, 100, 110));
        fromVendorOne.feedId = 60_001;
        fromVendorOne.quoteId = 11;
        LadderQuote fromVendorTwo = quote(1, 1, band(1, 200, 210));
        fromVendorTwo.feedId = 60_002;
        fromVendorTwo.quoteId = 22;

        quotes.update(0, 0, fromVendorOne);
        quotes.update(0, 0, fromVendorTwo);

        // One source, one cell: the second vendor's price replaced the first, and nothing counted or complained.
        assertPrices(0, 1, "200/210", NONE, NONE);
        assertEquals(22, quotes.quoteId(0, 1));
    }

    /**
     * Review finding C2, first half: position, not the wire feedId, decides the source. Two feeds with the same feedId
     * on the wire stay apart, because they are two subscriptions.
     */
    @Test
    void theSameFeedIdOnTwoSubscriptionsStaysTwoSources() {
        LadderQuote onFeedZero = quote(1, 1, band(1, 100, 110));
        onFeedZero.feedId = 60_001;
        LadderQuote onFeedOne = quote(1, 1, band(1, 200, 210));
        onFeedOne.feedId = 60_001;

        quotes.update(0, 0, onFeedZero);
        quotes.update(0, 1, onFeedOne);

        assertPrices(0, 1, "100/110", NONE, NONE);
        assertPrices(0, 5, "200/210", NONE, NONE);
    }

    /**
     * Review finding C2, second half: update stores unconditionally. A quote with an older stream sequence — a
     * duplicate after a retry, or a publisher that restarted — replaces a newer stored price without a word.
     */
    @Test
    void anOlderQuoteOverwritesANewerOneWithoutAWord() {
        LadderQuote newer = quote(1, 1, band(1, 100, 110));
        newer.streamSequence = 100;
        newer.quoteId = 100;
        LadderQuote older = quote(1, 1, band(1, 200, 210));
        older.streamSequence = 50;
        older.quoteId = 50;

        quotes.update(0, 0, newer);
        quotes.update(0, 0, older);

        assertPrices(0, 1, "200/210", NONE, NONE);
        assertEquals(50, quotes.quoteId(0, 1));
    }

    @Test
    void ignoresLevelsTooSmallForEveryBand() {
        LatestQuotes millions = new LatestQuotes(1, 1, 1, 1_000_000);

        assertFalse(millions.update(0, 0, quote(1, 1, band(1, 1, 1_000), band(2, 1, 1_000))));

        assertEquals(LatestQuotes.NO_BID, millions.bid(0, 1, 0));
    }

    @Test
    void rejectsBandsThatAreNotPositiveAndAscending() {
        for (long[] bad : new long[][] {{}, {0, 1}, {2, 1}, {1, 1}}) {
            assertThrows(IllegalArgumentException.class, () -> new LatestQuotes(1, 1, 1, bad));
        }
    }

    /** Checks the source's price in every band, each as bid/ask. */
    private void assertPrices(int slot, int source, String... expected) {
        List<String> actual = new ArrayList<>();
        for (int band = 0; band < quotes.bandCount(); band++) {
            long bid = quotes.bid(slot, source, band);
            long ask = quotes.ask(slot, source, band);
            boolean none = bid == LatestQuotes.NO_BID && ask == LatestQuotes.NO_ASK;
            actual.add(none ? NONE : bid + "/" + ask);
        }
        assertEquals(List.of(expected), actual);
    }
}
