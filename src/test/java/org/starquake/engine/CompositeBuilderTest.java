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

class CompositeBuilderTest {
    private final CompositeBuilder builder = new CompositeBuilder(2, 2, 3, 1, 3, 5);
    private final CompositeBook book = builder.newBook();

    @Test
    void takesTheBestOfEachSideAndNamesTheQuoteBehindIt() {
        LadderQuote first = quote(1, 1, band(1, 100, 110));
        first.quoteId = 41;
        LadderQuote second = quote(1, 2, band(1, 101, 112));
        second.quoteId = 42;
        builder.update(0, 0, first);
        builder.update(0, 0, second);

        assertBook(0, "1:101@2/110@1");
        assertEquals(42, book.bidQuoteIds[0]);
        assertEquals(41, book.askQuoteIds[0]);
    }

    @Test
    void pricesEachSizeFromTheSmallestLevelThatCoversIt() {
        builder.update(0, 0, quote(1, 1, band(5, 98, 112), band(1, 99, 111)));
        builder.update(0, 0, quote(1, 2, band(3, 100, 115)));

        // LP 2 covers 1 and 3 with its 3 level, and cannot fill 5.
        assertBook(0, "1:100@2/111@1", "3:100@2/112@1", "5:98@1/112@1");
    }

    @Test
    void replacesAnLpsPreviousPrices() {
        builder.update(0, 0, quote(1, 1, band(1, 105, 106), band(5, 104, 107)));
        assertTrue(builder.update(0, 0, quote(1, 1, band(1, 100, 110))));
        assertBook(0, "1:100@1/110@1");

        assertFalse(builder.update(0, 0, quote(1, 1)));
        assertBook(0);
    }

    @Test
    void withdrawsASource() {
        builder.update(0, 0, quote(1, 1, band(5, 101, 109)));
        builder.update(0, 0, quote(1, 2, band(1, 100, 110)));

        assertTrue(builder.withdraw(0, 0, 1));
        assertBook(0, "1:100@2/110@2");
        assertFalse(builder.withdraw(0, 0, 1));
        assertFalse(builder.withdraw(1, 0, 2));
    }

    @Test
    void cannotLoseABandToAnLpThatSendsManyTinySizes() {
        long[][] tiny = new long[LadderQuote.MAX_LEVELS][];
        for (int i = 0; i < tiny.length; i++) {
            tiny[i] = band(i + 1, 1, 1_000);
        }
        CompositeBuilder millions = new CompositeBuilder(1, 1, 2, 1_000_000, 5_000_000);
        CompositeBook millionsBook = millions.newBook();
        millions.update(0, 0, quote(1, 1, band(1_000_000, 100, 110), band(5_000_000, 99, 111)));

        assertFalse(millions.update(0, 0, quote(1, 2, tiny)));

        millions.build(0, millionsBook);
        assertEquals(100, millionsBook.bids[0]);
        assertEquals(99, millionsBook.bids[1]);
        assertEquals(111, millionsBook.asks[1]);
    }

    @Test
    void givesATieToTheLowerLp() {
        builder.update(0, 0, quote(1, 3, band(1, 100, 110)));
        builder.update(0, 0, quote(1, 2, band(1, 100, 110)));

        assertBook(0, "1:100@2/110@2");
    }

    @Test
    void treatsOneLpOnTwoFeedsAsTwoPrices() {
        builder.update(0, 0, quote(1, 2, band(1, 100, 110)));
        builder.update(0, 1, quote(1, 2, band(1, 101, 111)));

        assertBook(0, "1:101@2/110@2");
        assertEquals(1, book.bidFeeds[0]);
        assertEquals(0, book.askFeeds[0]);

        // Withdrawing it on one feed leaves the other.
        builder.withdraw(0, 1, 2);
        assertBook(0, "1:100@2/110@2");
        assertEquals(0, book.bidFeeds[0]);
    }

    @Test
    void keepsThePairsApart() {
        builder.update(0, 0, quote(1, 1, band(1, 100, 110)));
        builder.update(1, 0, quote(2, 2, band(1, 200, 210)));

        assertBook(0, "1:100@1/110@1");
        assertBook(1, "1:200@2/210@2");
    }

    @Test
    void rejectsBandsThatAreNotPositiveAndAscending() {
        for (long[] bad : new long[][] {{}, {0, 1}, {2, 1}, {1, 1}}) {
            assertThrows(IllegalArgumentException.class, () -> new CompositeBuilder(1, 1, 1, bad));
        }
    }

    /** Builds the slot's book and checks its priced bands, each as volume:bid@lp/ask@lp. */
    private void assertBook(int slot, String... bands) {
        builder.build(slot, book);
        List<String> actual = new ArrayList<>();
        for (int i = 0; i < book.bandCount; i++) {
            if (book.hasPrice(i)) {
                actual.add(book.volumes[i] + ":" + book.bids[i] + "@" + book.bidLpIds[i]
                        + "/" + book.asks[i] + "@" + book.askLpIds[i]);
            } else {
                assertEquals(CompositeBook.NO_PRICE, book.asks[i]);
            }
        }
        assertEquals(List.of(bands), actual);
    }
}
