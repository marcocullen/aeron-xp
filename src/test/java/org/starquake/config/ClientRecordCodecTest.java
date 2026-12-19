package org.starquake.config;

import org.agrona.concurrent.UnsafeBuffer;
import org.junit.jupiter.api.Test;
import org.starquake.Allocations;
import org.starquake.Packets;
import org.starquake.codec.DecodeResult;
import org.starquake.config.sbe.ClientRecordDecoder;
import org.starquake.config.sbe.MessageHeaderEncoder;
import org.starquake.refdata.PairRegistry;

import java.nio.ByteBuffer;
import java.util.function.Consumer;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ClientRecordCodecTest {
    private static final int HEADER = 8;
    private static final int BLOCK = ClientRecordDecoder.BLOCK_LENGTH;
    private static final int PAIRS_START = HEADER + BLOCK + 3;

    private final ClientRecordCodec codec = new ClientRecordCodec();
    private final UnsafeBuffer buffer = new UnsafeBuffer(ByteBuffer.allocateDirect(2048));

    @Test
    void roundTripsEveryFieldAtAnOffset() {
        for (int[] pairs : new int[][] {{1, 7, 28}, {}, all()}) {
            ClientRecord sent = record(pairs);
            int length = codec.encode(sent, buffer, 64);
            assertEquals(length, ClientRecordCodec.encodedLength(sent));

            ClientRecord received = new ClientRecord();
            assertEquals(DecodeResult.OK, codec.decode(buffer, 64, length, received));
            assertSame(sent, received);
        }
        assertEquals(0L, buffer.getLong(0), "nothing may be written before the offset");
    }

    @Test
    void aPairThatIsMissingHasNoSettingAnyMore() {
        ClientRecord known = record(1, 2, 3);
        int length = codec.encode(record(2), buffer, 0);
        codec.decode(buffer, 0, length, known);

        assertSame(record(2), known);
        assertEquals(known.general, known.overlay(1));
        assertEquals(known.general, known.overlay(3));
    }

    @Test
    void theLargestRecordFitsInOnePacket() {
        assertEquals(PairRegistry.DEFAULT.maxPairId(), ClientRecord.MAX_PAIRS, "room for every pair, and no more");
        ClientRecord largest = record(all());
        largest.name("ü".repeat(ClientRecord.MAX_NAME_BYTES / 2));

        int length = codec.encode(largest, buffer, 0);

        assertEquals(ClientRecordCodec.MAX_ENCODED_LENGTH, length);
        assertTrue(length <= Packets.MAX_PAYLOAD, length + " bytes");
    }

    @Test
    void rejectsATruncatedMessageAtEveryLength() {
        int length = codec.encode(record(4, 5), buffer, 0);
        for (int truncated = 0; truncated < length; truncated++) {
            assertRejected(DecodeResult.TOO_SHORT, truncated);
        }
    }

    @Test
    void rejectsOtherMessages() {
        int length = codec.encode(record(1), buffer, 0);
        new MessageHeaderEncoder().wrap(buffer, 0).schemaId(1);
        assertRejected(DecodeResult.WRONG_SCHEMA, length);

        new ClientListStateCodec().encode(new ClientListState(), buffer, 0);
        assertRejected(DecodeResult.WRONG_TEMPLATE, length);
        new TierConfigCodec().encode(new TierConfig(), buffer, 0);
        assertRejected(DecodeResult.WRONG_TEMPLATE, length);
    }

    @Test
    void rejectsAPairThatDoesNotExistOrComesTwice() {
        int pairLength = ClientRecordDecoder.PairsDecoder.sbeBlockLength();
        int second = PAIRS_START + pairLength + ClientRecordDecoder.PairsDecoder.pairIdEncodingOffset();
        for (int bad : new int[] {0, 29, 64, 65, -1, Integer.MIN_VALUE, 4}) {
            int length = codec.encode(record(4, 5), buffer, 0);
            buffer.putInt(second, bad);
            assertRejected(DecodeResult.BAD_PAIR, length);
        }
    }

    @Test
    void rejectsANameThatIsTooLong() {
        codec.encode(record(), buffer, 0);
        buffer.putByte(PAIRS_START, (byte) 200);
        assertRejected(DecodeResult.NAME_TOO_LONG, buffer.capacity());
        assertThrows(IllegalArgumentException.class, () -> record().name("ü".repeat(33)));
    }

    @Test
    void checksEveryLimit() {
        assertEquals(OverlayProblem.NONE, record(1, 28).check());
        assertProblem(OverlayProblem.CLIENT_ID, record -> record.clientId = 0);
        assertProblem(OverlayProblem.TIER, record -> record.tierId = 0);
        assertProblem(OverlayProblem.TIER, record -> record.tierId = 5);
        assertProblem(OverlayProblem.REVISION, record -> record.revision = 0);
        assertProblem(OverlayProblem.RATE, record -> record.maxRequestsPerSecond = 0);
        assertProblem(OverlayProblem.RATE, record -> record.maxRequestsPerSecond = 10_001);
        for (boolean general : new boolean[] {true, false}) {
            assertOverlay(general, OverlayProblem.NONE, overlay -> overlay.markupTicks = -50);
            assertOverlay(general, OverlayProblem.MARKUP, overlay -> overlay.markupTicks = -51);
            assertOverlay(general, OverlayProblem.NONE, overlay -> overlay.markupTicks = 200);
            assertOverlay(general, OverlayProblem.MARKUP, overlay -> overlay.markupTicks = 201);
            assertOverlay(general, OverlayProblem.SKEW, overlay -> overlay.skewTicks = -101);
            assertOverlay(general, OverlayProblem.SKEW, overlay -> overlay.skewTicks = 101);
            assertOverlay(general, OverlayProblem.MIN_SPREAD, overlay -> overlay.minSpreadTicks = 0);
            assertOverlay(general, OverlayProblem.MIN_SPREAD, overlay -> overlay.minSpreadTicks = 5_001);
            assertOverlay(general, OverlayProblem.MAX_AMOUNT, overlay -> overlay.maxAmount = 0);
        }
    }

    @Test
    void allocatesNothingForAKnownClient() {
        ClientRecord sent = record(all());
        ClientRecord known = new ClientRecord();
        long allocated = Allocations.onceWarm(() -> {
            for (int i = 0; i < 50_000; i++) {
                codec.decode(buffer, 0, codec.encode(sent, buffer, 0), known);
            }
        });
        assertTrue(allocated < 50_000, "allocated " + allocated + " bytes");
    }

    private static void assertProblem(OverlayProblem expected, Consumer<ClientRecord> edit) {
        ClientRecord record = record(3);
        edit.accept(record);
        assertEquals(expected, record.check());
    }

    private static void assertOverlay(boolean general, OverlayProblem expected,
                                      Consumer<Overlay> edit) {
        assertProblem(expected, record -> edit.accept(general ? record.general : record.own(3)));
    }

    private void assertRejected(DecodeResult expected, int length) {
        ClientRecord target = record(9);
        assertEquals(expected, codec.decode(buffer, 0, length, target), "length " + length);
        assertSame(record(9), target);
    }

    private static int[] all() {
        return IntStream.rangeClosed(1, ClientRecord.MAX_PAIRS).toArray();
    }

    private static ClientRecord record(int... pairs) {
        ClientRecord record = new ClientRecord();
        record.clientId = 4_711;
        record.tierId = 3;
        record.revision = Long.MAX_VALUE;
        record.maxRequestsPerSecond = 250;
        record.name("Zürich 1");
        fill(record.general, 5);
        for (int pairId : pairs) {
            fill(record.own(pairId), pairId);
            record.own(pairId).enabled = pairId % 2 == 0;
        }
        return record;
    }

    private static void fill(Overlay overlay, int seed) {
        overlay.enabled = true;
        overlay.markupTicks = -seed;
        overlay.skewTicks = seed - 20;
        overlay.minSpreadTicks = 100 + seed;
        overlay.maxAmount = 1_000_000_000_000L + seed;
    }

    private static void assertSame(ClientRecord expected, ClientRecord actual) {
        assertEquals(text(expected), text(actual));
    }

    private static String text(ClientRecord record) {
        StringBuilder text = new StringBuilder().append(record.clientId).append(' ').append(record.tierId).append(' ')
                .append(record.revision).append(' ').append(record.maxRequestsPerSecond).append(' ')
                .append(record.name()).append(" general ").append(text(record.general));
        for (int pairId = 1; pairId <= ClientRecord.MAX_PAIRS; pairId++) {
            if (record.hasOwn(pairId)) {
                text.append(" pair ").append(pairId).append(' ').append(text(record.overlay(pairId)));
            }
        }
        return text.toString();
    }

    private static String text(Overlay overlay) {
        return overlay.enabled + "/" + overlay.markupTicks + "/" + overlay.skewTicks + "/" + overlay.minSpreadTicks + "/"
                + overlay.maxAmount;
    }
}
