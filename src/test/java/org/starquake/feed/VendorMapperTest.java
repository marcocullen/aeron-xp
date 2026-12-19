package org.starquake.feed;

import com.sun.management.ThreadMXBean;
import org.agrona.concurrent.UnsafeBuffer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.starquake.codec.LadderQuote;
import org.starquake.refdata.LpRegistry;
import org.starquake.refdata.PairRegistry;
import org.starquake.sbe.InstrumentType;
import org.starquake.vendor.sbe.MessageHeaderDecoder;
import org.starquake.vendor.sbe.VendorTickDecoder;

import java.lang.management.ManagementFactory;
import java.nio.ByteBuffer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class VendorMapperTest {
    private final UnsafeBuffer buffer = new UnsafeBuffer(ByteBuffer.allocateDirect(1024));
    private final VendorTickDecoder tick = new VendorTickDecoder();
    private final VendorMapper mapper = new VendorMapper(PairRegistry.DEFAULT, LpRegistry.DEFAULT);
    private final LadderQuote quote = new LadderQuote();

    @Test
    void mapsEveryField() {
        assertEquals(MapResult.OK, map(new Ticks()));

        assertEquals(5, quote.quoteId);
        assertEquals(123_456, quote.sourceTimeNanos);
        assertEquals(1, quote.pairId);
        assertEquals(2, quote.lpId);
        assertEquals(InstrumentType.SPOT, quote.instrumentType);
        assertEquals(2, quote.levelCount);
        assertEquals(2_000_000, quote.volumes[1]);
        assertEquals(108_497_000, quote.bids[1]);
        assertEquals(108_503_000, quote.asks[1]);
    }

    @ParameterizedTest
    @CsvSource({
            "-5, 108498, 108498000",
            "-3, 149997, 14999700000",
            "-8, 7,      7",
            "0,  7,      700000000",
            "10, 9,      9000000000000000000",
    })
    void rescalesToUnitsOfOneHundredMillionth(int exponent, long mantissa, long expected) {
        Ticks ticks = new Ticks();
        ticks.exponent = exponent;
        ticks.bid = mantissa;
        ticks.ask = mantissa;
        ticks.bands = 1;

        assertEquals(MapResult.OK, map(ticks));
        assertEquals(expected, quote.bids[0]);
        assertEquals(expected, quote.asks[0]);
    }

    @ParameterizedTest
    @CsvSource({
            "-9,   108498, 108502",
            "11,   1,      1",
            "-128, 1,      1",
            "127,  1,      1",
            "0,    92233720369, 92233720369",
            "0,    -92233720369, 1",
            // The first band just fits, the second is one step higher.
            "0,    1,      92233720368",
    })
    void rejectsAPriceItCannotHoldExactly(int exponent, long bid, long ask) {
        Ticks ticks = new Ticks();
        ticks.exponent = exponent;
        ticks.bid = bid;
        ticks.ask = ask;

        assertWithdrawn(MapResult.PRICE_OUT_OF_RANGE, ticks);
    }

    @Test
    void leavesThePriceItselfToTheCleanser() {
        Ticks ticks = new Ticks();
        ticks.bid = 0;
        ticks.ask = -1;
        ticks.bands = 1;

        assertEquals(MapResult.OK, map(ticks));
        assertEquals(0, quote.bids[0]);
        assertEquals(-1_000, quote.asks[0]);
    }

    @Test
    void rejectsAnUnknownSymbol() {
        Ticks ticks = new Ticks();
        ticks.symbol = "EURUSX";

        assertUntouched(MapResult.UNKNOWN_SYMBOL, ticks);
    }

    @Test
    void rejectsAnUnknownLp() {
        Ticks ticks = new Ticks();
        ticks.lp = "NOPE";

        assertUntouched(MapResult.UNKNOWN_LP, ticks);
    }

    @Test
    void rejectsMoreBandsThanAQuoteCanHold() {
        Ticks ticks = new Ticks();
        ticks.bands = LadderQuote.MAX_LEVELS + 1;

        assertWithdrawn(MapResult.TOO_MANY_BANDS, ticks);
    }

    @Test
    void allocatesNothingPerTickOnceWarm() {
        ThreadMXBean threads = (ThreadMXBean) ManagementFactory.getThreadMXBean();
        map(new Ticks());
        int iterations = 100_000;

        mapRepeatedly(iterations);
        long before = threads.getCurrentThreadAllocatedBytes();
        mapRepeatedly(iterations);
        long allocated = threads.getCurrentThreadAllocatedBytes() - before;

        assertTrue(allocated < 100_000, "allocated " + allocated + " bytes");
    }

    private void mapRepeatedly(int times) {
        for (int i = 0; i < times; i++) {
            tick.sbeRewind();
            mapper.map(tick, quote);
        }
    }

    private MapResult map(Ticks ticks) {
        ticks.encode(buffer);
        tick.wrapAndApplyHeader(buffer, 0, new MessageHeaderDecoder());
        return mapper.map(tick, quote);
    }

    private void assertUntouched(MapResult expected, Ticks ticks) {
        quote.quoteId = -7;
        quote.levelCount = 3;

        assertEquals(expected, map(ticks));
        assertEquals(-7, quote.quoteId);
        assertEquals(3, quote.levelCount);
    }

    /** The quote names the source and has no levels, so publishing it withdraws the source's price. */
    private void assertWithdrawn(MapResult expected, Ticks ticks) {
        quote.levelCount = 3;

        assertEquals(expected, map(ticks));
        assertEquals(5, quote.quoteId);
        assertEquals(1, quote.pairId);
        assertEquals(2, quote.lpId);
        assertEquals(0, quote.levelCount);
    }
}
