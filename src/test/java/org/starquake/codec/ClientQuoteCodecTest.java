package org.starquake.codec;

import com.sun.management.ThreadMXBean;
import org.agrona.concurrent.UnsafeBuffer;
import org.junit.jupiter.api.Test;
import org.starquake.sbe.ClientQuoteDecoder;
import org.starquake.sbe.ClientQuoteEncoder;
import org.starquake.sbe.InstrumentType;
import org.starquake.sbe.MessageHeaderEncoder;

import java.lang.management.ManagementFactory;
import java.nio.ByteBuffer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ClientQuoteCodecTest {
    private final ClientQuoteCodec codec = new ClientQuoteCodec();
    private final UnsafeBuffer buffer = new UnsafeBuffer(ByteBuffer.allocateDirect(1024));

    @Test
    void roundTripsEveryFieldAtAnOffset() {
        ClientQuote received = new ClientQuote();

        // 0 bands is a message of its own: stop trading. The shorter ones also check that nothing is left over.
        for (int bands : new int[] {ClientQuote.MAX_BANDS, 4, 0}) {
            codec.encode(quote(bands), buffer, 64);
            assertEquals(DecodeResult.OK, codec.decode(buffer, 64, buffer.capacity() - 64, received));
            assertSameQuote(quote(bands), received);
        }
        assertEquals(0L, buffer.getLong(0), "nothing may be written before the offset");
    }

    @Test
    void knowsTheEncodedLengthInAdvance() {
        // header 8 + fixed fields 54 + group header 3 + 4 bands of 24
        assertEquals(8 + 54 + 3 + 4 * 24, codec.encode(quote(4), buffer, 0));
        assertEquals(codec.encode(quote(4), buffer, 0), ClientQuoteCodec.encodedLength(4));
    }

    @Test
    void rejectsATruncatedMessageAtEveryLength() {
        int length = codec.encode(quote(3), buffer, 0);

        for (int truncated = 0; truncated < length; truncated++) {
            assertRejected(DecodeResult.TOO_SHORT, truncated);
        }
        assertEquals(DecodeResult.OK, codec.decode(buffer, 0, length, new ClientQuote()));
    }

    @Test
    void rejectsAnotherSchemaAndAVendorQuote() {
        codec.encode(quote(1), buffer, 0);
        new MessageHeaderEncoder().wrap(buffer, 0).schemaId(100);
        assertRejected(DecodeResult.WRONG_SCHEMA, buffer.capacity());

        LadderQuote vendorQuote = new LadderQuote();
        vendorQuote.instrumentType = InstrumentType.SPOT;
        new VendorQuoteCodec().encode(vendorQuote, buffer, 0);
        assertRejected(DecodeResult.WRONG_TEMPLATE, buffer.capacity());
    }

    @Test
    void rejectsMoreBandsThanAQuoteCanHold() {
        ClientQuote tooMany = quote(1);
        tooMany.bandCount = ClientQuote.MAX_BANDS + 1;
        assertThrows(IllegalArgumentException.class, () -> codec.encode(tooMany, buffer, 0));

        ClientQuoteEncoder encoder = new ClientQuoteEncoder();
        encoder.wrapAndApplyHeader(buffer, 0, new MessageHeaderEncoder())
                .bandsCount(ClientQuote.MAX_BANDS + 1);
        assertRejected(DecodeResult.TOO_MANY_LEVELS, buffer.capacity());
    }

    /** The version says which fields the sender knew. */
    @Test
    void theMessageIsStampedWithTheVersionThatLastChangedIt() {
        codec.encode(quote(1), buffer, 0);

        assertEquals(4, ClientQuoteDecoder.SCHEMA_VERSION);
        assertEquals(4, buffer.getShort(6), "version in the header");
    }

    /**
     * A reader built before version 4 finds its fields where they were, and skips the new ones by the block length in the
     * header. This does what such a reader does: it goes by the offsets of version 3 alone.
     */
    @Test
    void aReaderOfVersion3StillReadsIt() {
        int length = codec.encode(quote(2), buffer, 0);

        int block = 8;
        int blockLength = buffer.getShort(0);
        assertTrue(blockLength > 38, "longer than version 3's, so not taken for a short message");
        assertEquals(42, buffer.getLong(block));
        assertEquals(-43, buffer.getLong(block + 8));
        assertEquals(-44, buffer.getLong(block + 16));
        assertEquals(7, buffer.getInt(block + 24));
        assertEquals(Long.MAX_VALUE, buffer.getLong(block + 28));
        assertEquals(3, buffer.getByte(block + 36));
        assertEquals(SendReason.BREAKOUT.id, buffer.getByte(block + 37));
        int group = block + blockLength;
        assertEquals(2, buffer.getByte(group + 2), "bands");
        assertEquals(1_000_000, buffer.getLong(group + 3));
        assertEquals(length, group + 3 + 2 * 24);
    }

    /** An engine of the old version cannot say when the vendor sent its tick, so we do not guess. */
    @Test
    void refusesAQuoteOfVersion3() {
        codec.encode(quote(0), buffer, 0);
        buffer.putShort(0, (short) 38);
        buffer.putShort(6, (short) 3);
        buffer.putByte(8 + 38 + 2, (byte) 0);
        assertRejected(DecodeResult.TOO_SHORT, 8 + 38 + 3);
    }

    @Test
    void allocatesNothingPerMessageOnceWarm() {
        ThreadMXBean threads = (ThreadMXBean) ManagementFactory.getThreadMXBean();
        ClientQuote sent = quote(4);
        ClientQuote received = new ClientQuote();
        int iterations = 100_000;

        roundTrip(sent, received, iterations);
        long before = threads.getCurrentThreadAllocatedBytes();
        roundTrip(sent, received, iterations);
        long allocated = threads.getCurrentThreadAllocatedBytes() - before;

        assertTrue(allocated < 100_000, "allocated " + allocated + " bytes");
    }

    private void roundTrip(ClientQuote sent, ClientQuote received, int times) {
        for (int i = 0; i < times; i++) {
            codec.encode(sent, buffer, 0);
            codec.decode(buffer, 0, buffer.capacity(), received);
        }
    }

    private void assertRejected(DecodeResult expected, int length) {
        ClientQuote target = quote(2);
        assertEquals(expected, codec.decode(buffer, 0, length, target), "length " + length);
        assertSameQuote(quote(2), target);
    }

    private static ClientQuote quote(int bands) {
        ClientQuote quote = new ClientQuote();
        quote.sequence = 42;
        quote.sendTimeNanos = -43;
        quote.newestReceiveTimeNanos = -44;
        quote.newestSourceTimeNanos = -45;
        quote.heldNanos = 46;
        quote.pairId = 7;
        quote.tierId = 3;
        quote.configRevision = Long.MAX_VALUE;
        quote.sendReason = SendReason.BREAKOUT.id;
        quote.bandCount = bands;
        for (int i = 0; i < bands; i++) {
            quote.volumes[i] = 1_000_000L * (i + 1);
            quote.bids[i] = 108_512_000L - 100 * i;
            quote.asks[i] = 108_515_000L + 100 * i;
        }
        return quote;
    }

    private static void assertSameQuote(ClientQuote expected, ClientQuote actual) {
        assertEquals(expected.sequence, actual.sequence);
        assertEquals(expected.sendTimeNanos, actual.sendTimeNanos);
        assertEquals(expected.newestReceiveTimeNanos, actual.newestReceiveTimeNanos);
        assertEquals(expected.newestSourceTimeNanos, actual.newestSourceTimeNanos);
        assertEquals(expected.heldNanos, actual.heldNanos);
        assertEquals(expected.pairId, actual.pairId);
        assertEquals(expected.tierId, actual.tierId);
        assertEquals(expected.configRevision, actual.configRevision);
        assertEquals(expected.sendReason, actual.sendReason);
        assertEquals(expected.bandCount, actual.bandCount);
        for (int i = 0; i < expected.bandCount; i++) {
            assertEquals(expected.volumes[i], actual.volumes[i], "volume " + i);
            assertEquals(expected.bids[i], actual.bids[i], "bid " + i);
            assertEquals(expected.asks[i], actual.asks[i], "ask " + i);
        }
    }
}
