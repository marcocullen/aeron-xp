package org.starquake.engine;

import org.junit.jupiter.api.Test;
import org.starquake.codec.LadderQuote;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.starquake.engine.Quotes.band;
import static org.starquake.engine.Quotes.quote;

class CompositeBuilderTest {
    private final CompositeBuilder builder = new CompositeBuilder(2, 2, 3);
    private final CompositeBook book = new CompositeBook();

    @Test
    void passesOneLpThrough() {
        LadderQuote quote = quote(1, 2, band(1, 100, 110), band(5, 99, 111));
        quote.quoteId = 42;
        quote.sourceTimeNanos = 43;

        builder.update(0, 0, quote, book);

        assertBook("1:100@2/110@2", "5:99@2/111@2");
        assertEquals(1, book.pairId);
        assertEquals(42, book.quoteId);
        assertEquals(43, book.sourceTimeNanos);
    }

    @Test
    void takesTheBestOfEachSideAndSaysWhoGaveIt() {
        builder.update(0, 0, quote(1, 1, band(1, 100, 110)), book);
        builder.update(0, 0, quote(1, 2, band(1, 101, 112)), book);

        assertBook("1:101@2/110@1");
    }

    @Test
    void pricesEachSizeFromTheSmallestBandThatCoversIt() {
        builder.update(0, 0, quote(1, 1, band(5, 98, 112), band(1, 99, 111)), book);
        builder.update(0, 0, quote(1, 2, band(3, 100, 115)), book);

        // LP 2 covers 1 and 3 with its 3 band, and cannot fill 5.
        assertBook("1:100@2/111@1", "3:100@2/112@1", "5:98@1/112@1");
    }

    @Test
    void replacesAnLpsPreviousLadder() {
        builder.update(0, 0, quote(1, 1, band(1, 105, 106), band(5, 104, 107)), book);
        builder.update(0, 0, quote(1, 1, band(1, 100, 110)), book);

        assertBook("1:100@1/110@1");

        builder.update(0, 0, quote(1, 1), book);
        assertBook();
    }

    @Test
    void givesATieToTheLowerLp() {
        builder.update(0, 0, quote(1, 3, band(1, 100, 110)), book);
        builder.update(0, 0, quote(1, 2, band(1, 100, 110)), book);

        assertBook("1:100@2/110@2");
    }

    @Test
    void treatsOneLpOnTwoFeedsAsTwoPrices() {
        builder.update(0, 0, quote(1, 2, band(1, 100, 110)), book);
        builder.update(0, 1, quote(1, 2, band(1, 101, 111)), book);

        assertBook("1:101@2/110@2");
        assertEquals(1, book.bidFeeds[0]);
        assertEquals(0, book.askFeeds[0]);

        // Withdrawing it on one feed leaves the other.
        builder.update(0, 1, quote(1, 2), book);
        assertBook("1:100@2/110@2");
        assertEquals(0, book.bidFeeds[0]);
    }

    @Test
    void keepsThePairsApart() {
        builder.update(0, 0, quote(1, 1, band(1, 100, 110)), book);
        builder.update(1, 0, quote(2, 2, band(1, 200, 210)), book);

        assertBook("1:200@2/210@2");
    }

    @Test
    void keepsTheSmallestSizesWhenThereAreTooMany() {
        long[][] even = new long[10][];
        long[][] odd = new long[10][];
        for (int i = 0; i < 10; i++) {
            even[i] = band(2 * i + 2, 100, 110);
            odd[i] = band(2 * i + 1, 100, 110);
        }
        builder.update(0, 0, quote(1, 1, even), book);
        builder.update(0, 0, quote(1, 2, odd), book);

        assertEquals(10, book.levelCount);
        for (int i = 0; i < 10; i++) {
            assertEquals(i + 1, book.volumes[i]);
        }
    }

    /** Each level as volume:bid@lp/ask@lp. */
    private void assertBook(String... levels) {
        List<String> actual = new ArrayList<>();
        for (int i = 0; i < book.levelCount; i++) {
            actual.add(book.volumes[i] + ":" + book.bids[i] + "@" + book.bidLpIds[i]
                    + "/" + book.asks[i] + "@" + book.askLpIds[i]);
        }
        assertEquals(List.of(levels), actual);
    }
}
