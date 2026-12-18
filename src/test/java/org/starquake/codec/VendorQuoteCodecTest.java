package org.starquake.codec;

import com.sun.management.ThreadMXBean;
import org.agrona.concurrent.UnsafeBuffer;
import org.junit.jupiter.api.Test;
import org.starquake.sbe.InstrumentType;
import org.starquake.sbe.MessageHeaderEncoder;
import org.starquake.sbe.VendorQuoteEncoder;

import java.lang.management.ManagementFactory;
import java.nio.ByteBuffer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class VendorQuoteCodecTest {
    private final VendorQuoteCodec codec = new VendorQuoteCodec();
    private final UnsafeBuffer buffer = new UnsafeBuffer(ByteBuffer.allocateDirect(1024));

    @Test
    void roundTripsEveryField() {
        LadderQuote sent = quote(3);
        LadderQuote received = new LadderQuote();

        codec.encode(sent, buffer, 0);
        codec.decode(buffer, 0, received);

        assertSameQuote(sent, received);
    }

    @Test
    void returnsTheBytesWrittenIncludingTheHeader() {
        // header 8 + fixed fields 23 + group header 3 + 3 levels of 24
        assertEquals(8 + 23 + 3 + 3 * 24, codec.encode(quote(3), buffer, 0));
    }

    @Test
    void honoursTheOffset() {
        LadderQuote sent = quote(2);
        LadderQuote received = new LadderQuote();

        codec.encode(sent, buffer, 128);
        codec.decode(buffer, 128, received);

        assertSameQuote(sent, received);
        assertEquals(0L, buffer.getLong(0), "nothing may be written before the offset");
    }

    @Test
    void reusingTheTargetWithAShorterLadderUpdatesTheLevelCount() {
        LadderQuote received = new LadderQuote();
        codec.encode(quote(4), buffer, 0);
        codec.decode(buffer, 0, received);

        LadderQuote topOfBookOnly = quote(1);
        codec.encode(topOfBookOnly, buffer, 0);
        codec.decode(buffer, 0, received);

        assertSameQuote(topOfBookOnly, received);
    }

    @Test
    void rejectsAMessageOfAnotherType() {
        codec.encode(quote(1), buffer, 0);
        new MessageHeaderEncoder().wrap(buffer, 0).templateId(VendorQuoteEncoder.TEMPLATE_ID + 1);

        assertThrows(IllegalArgumentException.class, () -> codec.decode(buffer, 0, new LadderQuote()));
    }

    @Test
    void rejectsMoreLevelsThanAQuoteCanHold() {
        LadderQuote tooDeep = quote(1);
        tooDeep.levelCount = LadderQuote.MAX_LEVELS + 1;

        assertThrows(IllegalArgumentException.class, () -> codec.encode(tooDeep, buffer, 0));
    }

    @Test
    void leavesTheTargetUntouchedWhenTheWireLadderIsTooDeep() {
        VendorQuoteEncoder encoder = new VendorQuoteEncoder();
        encoder.wrapAndApplyHeader(buffer, 0, new MessageHeaderEncoder()).quoteId(99);
        VendorQuoteEncoder.LevelsEncoder levels = encoder.levelsCount(LadderQuote.MAX_LEVELS + 1);
        for (int i = 0; i <= LadderQuote.MAX_LEVELS; i++) {
            levels.next().volume(1).bid(1).ask(2);
        }
        LadderQuote target = quote(2);

        assertThrows(IllegalArgumentException.class, () -> codec.decode(buffer, 0, target));
        assertSameQuote(quote(2), target);
    }

    @Test
    void allocatesNothingPerMessageOnceWarm() {
        ThreadMXBean threads = (ThreadMXBean) ManagementFactory.getThreadMXBean();
        LadderQuote sent = quote(4);
        LadderQuote received = new LadderQuote();
        int iterations = 100_000;

        roundTrip(sent, received, iterations);
        long before = threads.getCurrentThreadAllocatedBytes();
        roundTrip(sent, received, iterations);
        long allocated = threads.getCurrentThreadAllocatedBytes() - before;

        // One object per message would be at least 1.6 MB; the slack only absorbs measurement noise.
        assertTrue(allocated < 100_000, "allocated " + allocated + " bytes");
    }

    private void roundTrip(LadderQuote sent, LadderQuote received, int times) {
        for (int i = 0; i < times; i++) {
            codec.encode(sent, buffer, 0);
            codec.decode(buffer, 0, received);
        }
    }

    private static LadderQuote quote(int levels) {
        LadderQuote quote = new LadderQuote();
        quote.quoteId = 42;
        quote.sourceTimeNanos = 1_000_000_123L;
        quote.pairId = 7;
        quote.lpId = 3;
        quote.instrumentType = InstrumentType.NDF;
        quote.levelCount = levels;
        for (int i = 0; i < levels; i++) {
            quote.volumes[i] = 1_000_000L * (i + 1);
            quote.bids[i] = 108_512_000L - 100 * i;
            quote.asks[i] = 108_515_000L + 100 * i;
        }
        return quote;
    }

    private static void assertSameQuote(LadderQuote expected, LadderQuote actual) {
        assertEquals(expected.quoteId, actual.quoteId);
        assertEquals(expected.sourceTimeNanos, actual.sourceTimeNanos);
        assertEquals(expected.pairId, actual.pairId);
        assertEquals(expected.lpId, actual.lpId);
        assertEquals(expected.instrumentType, actual.instrumentType);
        assertEquals(expected.levelCount, actual.levelCount);
        for (int i = 0; i < expected.levelCount; i++) {
            assertEquals(expected.volumes[i], actual.volumes[i], "volume " + i);
            assertEquals(expected.bids[i], actual.bids[i], "bid " + i);
            assertEquals(expected.asks[i], actual.asks[i], "ask " + i);
        }
    }
}
