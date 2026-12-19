package org.starquake.engine;

import org.junit.jupiter.api.Test;
import org.starquake.codec.ClientQuote;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

class PassThroughPricerTest {
    private static final long NONE = CompositeBook.NO_PRICE;

    private final ClientQuote quote = new ClientQuote();

    /** Each row is a book of bands 1, 5 and 10 as bid, ask, bid, ask, ..., then what the client should see. */
    @Test
    void showsOnlyWhatCanBeTradedOn() {
        assertPriced("all good", book(100, 110, 99, 111, 98, 112), "1:100/110", "5:99/111", "10:98/112");
        assertPriced("first band missing", book(NONE, NONE, 99, 111, 98, 112), "5:99/111", "10:98/112");
        assertPriced("last band missing", book(100, 110, 99, 111, NONE, NONE), "1:100/110", "5:99/111");
        assertPriced("middle band crossed", book(100, 110, 112, 111, 98, 112), "1:100/110", "10:98/112");
        assertPriced("bid equals ask", book(110, 110, 99, 111, 98, 112), "5:99/111", "10:98/112");
        assertPriced("one point wide", book(109, 110, NONE, NONE, NONE, NONE), "1:109/110");
        assertPriced("missing and crossed", book(NONE, NONE, 112, 111, NONE, NONE));
        assertPriced("empty", book(NONE, NONE, NONE, NONE, NONE, NONE));
    }

    private void assertPriced(String name, CompositeBook book, String... expected) {
        // The same quote is used for every row, so nothing may be left over from the one before.
        new PassThroughPricer().price(book, quote);
        List<String> actual = new ArrayList<>();
        for (int i = 0; i < quote.bandCount; i++) {
            actual.add(quote.volumes[i] + ":" + quote.bids[i] + "/" + quote.asks[i]);
        }
        assertEquals(List.of(expected), actual, name);
    }

    private static CompositeBook book(long... prices) {
        CompositeBook book = new CompositeBook(1, 5, 10);
        for (int band = 0; band < book.bandCount; band++) {
            book.bids[band] = prices[2 * band];
            book.asks[band] = prices[2 * band + 1];
        }
        return book;
    }
}
