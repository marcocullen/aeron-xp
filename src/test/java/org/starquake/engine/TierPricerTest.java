package org.starquake.engine;

import org.junit.jupiter.api.Test;
import org.starquake.codec.ClientQuote;
import org.starquake.config.TierConfig;
import org.starquake.refdata.ClientTier;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Random;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class TierPricerTest {
    private static final long NONE = CompositeBook.NO_PRICE;
    private static final long TICK = 1_000;
    private static final long YEN_TICK = 100_000;

    private final ClientQuote quote = new ClientQuote();

    /** Each row: the market in units of 1e-8, the configuration, and what the tier is shown. */
    @Test
    void pricesOneBand() {
        // The market is 1.08500 / 1.08504, so 4 ticks wide with the mid on a tick.
        long bid = 108_500_000;
        long ask = 108_504_000;
        assertPrice("the market as it is", bid, ask, c -> { }, "108500000/108504000");
        assertPrice("markup on each side", bid, ask, c -> c.markupTicks[0] = 3, "108497000/108507000");
        assertPrice("skew up", bid, ask, c -> c.skewTicks = 2, "108502000/108506000");
        assertPrice("skew down", bid, ask, c -> c.skewTicks = -7, "108493000/108497000");
        assertPrice("skew and markup", bid, ask, c -> {
            c.skewTicks = -7;
            c.markupTicks[0] = 1;
        }, "108492000/108498000");
        assertPrice("minimum below the market's own", bid, ask, c -> c.minSpreadTicks = 4, "108500000/108504000");
        assertPrice("widened to the minimum", bid, ask, c -> c.minSpreadTicks = 10, "108497000/108507000");
        assertPrice("markup counts towards the minimum", bid, ask, c -> {
            c.markupTicks[0] = 2;
            c.minSpreadTicks = 8;
        }, "108498000/108506000");
        assertPrice("odd minimum, so half a tick a side, rounded outwards", bid, ask, c -> c.minSpreadTicks = 5,
                "108499000/108505000");

        assertPrice("odd spread in ticks", 108_500_000, 108_503_000, c -> { }, "108500000/108503000");
        assertPrice("odd spread, even minimum", 108_500_000, 108_503_000, c -> c.minSpreadTicks = 4,
                "108499000/108504000");
        assertPrice("off the tick, rounded outwards", 108_500_001, 108_503_999, c -> { }, "108500000/108504000");
        assertPrice("one unit wide, mid on half a unit", 108_500_000, 108_500_001, c -> { }, "108500000/108501000");
        assertPrice("one unit wide, across a tick", 108_499_999, 108_500_001, c -> { }, "108499000/108501000");
        assertPrice("half a unit is not lost: ask is 108,504,000.5 before rounding", 108_500_000, 108_500_001,
                c -> c.minSpreadTicks = 8, "108496000/108505000");
    }

    @Test
    void aSpreadOnTheMaximumIsShownAndOneUnitMoreIsNot() {
        assertPrice("on the limit", 108_500_000, 108_504_000, c -> c.maxSpreadTicks = 4, "108500000/108504000");
        assertPrice("a unit over", 108_500_000, 108_504_001, c -> c.maxSpreadTicks = 4, null);
        assertPrice("on the limit after markup", 108_500_000, 108_504_000, c -> {
            c.markupTicks[0] = 3;
            c.maxSpreadTicks = 10;
        }, "108497000/108507000");
        assertPrice("over it after markup", 108_500_000, 108_504_000, c -> {
            c.markupTicks[0] = 3;
            c.maxSpreadTicks = 9;
        }, null);
        assertPrice("minimum equal to maximum", 108_500_000, 108_502_000, c -> {
            c.minSpreadTicks = 6;
            c.maxSpreadTicks = 6;
        }, "108498000/108504000");
        // Six ticks shown for a limit of four: the limit is for the price before rounding.
        assertPrice("rounding does not count", 108_500_500, 108_504_500, c -> c.maxSpreadTicks = 4,
                "108500000/108505000");
    }

    @Test
    void pricesAYenPair() {
        long bid = 15_012_300_000L;
        long ask = 15_013_500_000L;
        assertEquals("15012200000/15013600000", price(book(bid, ask), YEN_TICK, c -> c.markupTicks[0] = 1));
        assertEquals("15011100000/15012700000", price(book(bid, ask), YEN_TICK, c -> {
            c.skewTicks = -10;
            c.minSpreadTicks = 15;
        }), "a mid on a tick and 7.5 ticks a side");
        assertEquals("15012300000/15013600000", price(book(bid, ask + 1), YEN_TICK, c -> { }));
    }

    @Test
    void neverShowsABidThatIsNotPositive() {
        assertPrice("a tick is left", 3_000, 5_000, c -> c.skewTicks = -2, "1000/3000");
        assertPrice("nothing is left", 3_000, 5_000, c -> c.skewTicks = -3, null);
        assertPrice("rounded down to nothing", 999, 5_000, c -> { }, null);
        assertPrice("below zero, off the tick", 2_500, 5_500, c -> c.skewTicks = -4, null);
    }

    /** Each row is a book of bands 1, 5 and 10, in ticks, as bid, ask, bid, ask, ... */
    @Test
    void showsOnlyTheBandsThatCanBeTradedOn() {
        assertBands("all good", book(100, 110, 99, 111, 98, 112), c -> { }, 0b111, "1:100/110", "5:99/111",
                "10:98/112");
        assertBands("first missing", book(NONE, NONE, 99, 111, 98, 112), c -> { }, 0b110, "5:99/111", "10:98/112");
        assertBands("last missing", book(100, 110, 99, 111, NONE, NONE), c -> { }, 0b011, "1:100/110", "5:99/111");
        assertBands("middle crossed", book(100, 110, 112, 111, 98, 112), c -> { }, 0b101, "1:100/110", "10:98/112");
        assertBands("bid equals ask", book(110, 110, 99, 111, 98, 112), c -> { }, 0b110, "5:99/111", "10:98/112");
        assertBands("a crossed band is not saved by a markup", book(112, 111, 99, 111, 98, 112),
                c -> c.markupTicks[0] = 50, 0b110, "5:99/111", "10:98/112");
        assertBands("empty", book(NONE, NONE, NONE, NONE, NONE, NONE), c -> { }, 0);
        assertBands("a markup per band", book(100, 110, 99, 111, 98, 112), c -> {
            c.markupTicks[1] = 1;
            c.markupTicks[2] = 2;
        }, 0b111, "1:100/110", "5:98/112", "10:96/114");
        assertBands("the largest band on the limit", book(100, 110, 99, 111, 98, 112), c -> c.maxVolume = 5, 0b011,
                "1:100/110", "5:99/111");
        assertBands("just under a band", book(100, 110, 99, 111, 98, 112), c -> c.maxVolume = 9, 0b011,
                "1:100/110", "5:99/111");
        assertBands("only the wide band is over the maximum", book(100, 110, 99, 111, 98, 112),
                c -> c.maxSpreadTicks = 12, 0b011, "1:100/110", "5:99/111");
        assertBands("off", book(100, 110, 99, 111, 98, 112), c -> c.enabled = false, 0);
    }

    /** Whatever the numbers: on a tick, never tighter than asked, and never more than a tick wider on either side. */
    @Test
    void roundingIsAlwaysOutwardsAndLessThanATick() {
        Random random = new Random(10);
        for (int i = 0; i < 100_000; i++) {
            long tick = random.nextBoolean() ? TICK : YEN_TICK;
            long bid = random.nextLong(400 * tick, 200_000 * tick);
            long ask = bid + random.nextLong(1, 50 * tick);
            int markup = random.nextInt(50);
            int minimum = random.nextInt(100);
            int skew = random.nextInt(-100, 101);
            String shown = price(book(bid, ask), tick, c -> {
                c.markupTicks[0] = markup;
                c.minSpreadTicks = minimum;
                c.skewTicks = skew;
            });
            long ourBid = quote.bids[0];
            long ourAsk = quote.asks[0];
            // Exact, because everything is counted twice.
            long doubleMid = bid + ask + 2 * skew * tick;
            long spread = Math.max(ask - bid + 2 * markup * tick, minimum * tick);
            String row = bid + "/" + ask + " -> " + shown;
            assertEquals(0, ourBid % tick, row);
            assertEquals(0, ourAsk % tick, row);
            long bidGivenUp = doubleMid - spread - 2 * ourBid;
            long askGivenUp = 2 * ourAsk - (doubleMid + spread);
            assertTrue(bidGivenUp >= 0 && bidGivenUp < 2 * tick, row);
            assertTrue(askGivenUp >= 0 && askGivenUp < 2 * tick, row);
        }
    }

    private void assertPrice(String name, long bid, long ask, Consumer<TierConfig> edit, String expected) {
        assertEquals(expected, price(book(bid, ask), TICK, edit), name);
    }

    private String price(CompositeBook book, long tick, Consumer<TierConfig> edit) {
        TierPricer.price(book, config(edit), tick, quote);
        return quote.bandCount == 0 ? null : quote.bids[0] + "/" + quote.asks[0];
    }

    private void assertBands(String name, CompositeBook book, Consumer<TierConfig> edit, int expectedSet,
                             String... expected) {
        // The same quote is used for every row, so nothing may be left over from the one before.
        assertEquals(expectedSet, TierPricer.price(book, config(edit), 1, quote), name);
        List<String> actual = new ArrayList<>();
        for (int i = 0; i < quote.bandCount; i++) {
            actual.add(quote.volumes[i] + ":" + quote.bids[i] + "/" + quote.asks[i]);
        }
        assertEquals(List.of(expected), actual, name);
    }

    private static TierConfig config(Consumer<TierConfig> edit) {
        TierConfig config = FakeConfigs.open(1, ClientTier.GOLD);
        edit.accept(config);
        return config;
    }

    /** Bands of 1, 5 and 10, as many as there are prices for. */
    private static CompositeBook book(long... prices) {
        CompositeBook book = new CompositeBook(Arrays.copyOf(new long[] {1, 5, 10}, prices.length / 2));
        for (int band = 0; band < book.bandCount; band++) {
            book.bids[band] = prices[2 * band];
            book.asks[band] = prices[2 * band + 1];
        }
        return book;
    }
}
