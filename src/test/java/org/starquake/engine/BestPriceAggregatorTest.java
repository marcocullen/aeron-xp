package org.starquake.engine;

import org.junit.jupiter.api.Test;
import org.starquake.codec.LadderQuote;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.starquake.engine.Quotes.band;
import static org.starquake.engine.Quotes.quote;

class BestPriceAggregatorTest {
    private final LatestQuotes quotes = new LatestQuotes(2, 2, 3, 1, 3, 5);
    private final Aggregator aggregator = new BestPriceAggregator(3);
    private final CompositeBook book = new CompositeBook(1, 3, 5);

    @Test
    void takesTheBestOfEachSideAndNamesTheQuoteBehindIt() {
        LadderQuote first = quote(1, 1, band(1, 100, 110));
        first.quoteId = 41;
        LadderQuote second = quote(1, 2, band(1, 101, 112));
        second.quoteId = 42;
        quotes.update(0, 0, first);
        quotes.update(0, 0, second);

        assertBook(0, "1:101@2/110@1");
        assertEquals(42, book.bidQuoteIds[0]);
        assertEquals(41, book.askQuoteIds[0]);
    }

    @Test
    void givesATieToTheLowerLp() {
        quotes.update(0, 0, quote(1, 3, band(1, 100, 110)));
        quotes.update(0, 0, quote(1, 2, band(1, 100, 110)));

        assertBook(0, "1:100@2/110@2");
    }

    @Test
    void treatsOneLpOnTwoFeedsAsTwoPrices() {
        quotes.update(0, 0, quote(1, 2, band(1, 100, 110)));
        quotes.update(0, 1, quote(1, 2, band(1, 101, 111)));

        assertBook(0, "1:101@2/110@2");
        assertEquals(1, book.bidFeeds[0]);
        assertEquals(0, book.askFeeds[0]);

        // Withdrawing it on one feed leaves the other.
        quotes.withdraw(0, 1, 2);
        assertBook(0, "1:100@2/110@2");
        assertEquals(0, book.bidFeeds[0]);
    }

    @Test
    void clearsABandThatNoSourceCanFillAnyMore() {
        quotes.update(0, 0, quote(1, 1, band(5, 100, 110)));
        assertBook(0, "1:100@1/110@1", "3:100@1/110@1", "5:100@1/110@1");

        quotes.update(0, 0, quote(1, 1, band(1, 100, 110)));
        assertBook(0, "1:100@1/110@1");
        assertBook(1);
    }

    /** Builds the slot's book and checks its priced bands, each as volume:bid@lp/ask@lp. */
    private void assertBook(int slot, String... bands) {
        aggregator.aggregate(quotes, slot, book);
        List<String> actual = new ArrayList<>();
        for (int i = 0; i < book.bandCount; i++) {
            if (book.hasPrice(i)) {
                actual.add(book.volumes[i] + ":" + book.bids[i] + "@" + book.bidLpIds[i]
                        + "/" + book.asks[i] + "@" + book.askLpIds[i]);
            } else {
                assertEquals(CompositeBook.NO_PRICE, book.asks[i]);
                assertEquals(CompositeBook.NO_SOURCE, book.bidFeeds[i]);
                assertEquals(CompositeBook.NO_SOURCE, book.askFeeds[i]);
            }
        }
        assertEquals(List.of(bands), actual);
    }
}
