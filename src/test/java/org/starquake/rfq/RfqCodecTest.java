package org.starquake.rfq;

import org.agrona.concurrent.UnsafeBuffer;
import org.junit.jupiter.api.Test;
import org.starquake.Allocations;
import org.starquake.Packets;
import org.starquake.codec.DecodeResult;
import org.starquake.refdata.CurrencyCode;
import org.starquake.refdata.PairRegistry;
import org.starquake.rfq.sbe.MessageHeaderEncoder;
import org.starquake.rfq.sbe.QuoteAnswerDecoder;

import java.lang.reflect.Array;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.nio.ByteBuffer;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Requests and answers on the wire. */
class RfqCodecTest {
    private final RfqRequestCodec requests = new RfqRequestCodec();
    private final RfqAnswerCodec answers = new RfqAnswerCodec();
    private final UnsafeBuffer buffer = new UnsafeBuffer(ByteBuffer.allocateDirect(2048));

    @Test
    void aRequestRoundTripsAtAnOffset() throws IllegalAccessException {
        requests.encode(request(), buffer, 64);
        RfqRequest received = new RfqRequest();
        assertEquals(DecodeResult.OK, requests.decode(buffer, 64, RfqRequestCodec.ENCODED_LENGTH, received));
        assertSame(request(), received, 0);
        assertEquals(0L, buffer.getLong(0), "nothing may be written before the offset");
    }

    @Test
    void anAnswerRoundTripsAtAnOffset() throws IllegalAccessException {
        RfqAnswer received = new RfqAnswer();
        for (int matches : new int[] {RfqAnswer.MAX_MATCHES, 3, 0}) {
            int length = answers.encode(answer(matches), buffer, 64);
            assertEquals(length, RfqAnswerCodec.encodedLength(matches));
            assertEquals(DecodeResult.OK, answers.decode(buffer, 64, length, received));
            assertSame(answer(matches), received, matches);
        }
        assertEquals(0L, buffer.getLong(0), "nothing may be written before the offset");
    }

    @Test
    void theLongestAnswerFitsInOnePacket() {
        assertTrue(RfqAnswerCodec.MAX_ENCODED_LENGTH <= Packets.MAX_PAYLOAD,
                RfqAnswerCodec.MAX_ENCODED_LENGTH + " bytes");
    }

    @Test
    void rejectsATruncatedMessageAtEveryLength() throws IllegalAccessException {
        requests.encode(request(), buffer, 0);
        for (int length = 0; length < RfqRequestCodec.ENCODED_LENGTH; length++) {
            assertRequestRejected(DecodeResult.TOO_SHORT, length);
        }
        int full = answers.encode(answer(2), buffer, 0);
        for (int length = 0; length < full; length++) {
            assertAnswerRejected(DecodeResult.TOO_SHORT, length);
        }
    }

    @Test
    void rejectsTheOtherMessageAndAnotherSchema() throws IllegalAccessException {
        answers.encode(answer(1), buffer, 0);
        assertRequestRejected(DecodeResult.WRONG_TEMPLATE, buffer.capacity());
        requests.encode(request(), buffer, 0);
        assertAnswerRejected(DecodeResult.WRONG_TEMPLATE, buffer.capacity());
        new MessageHeaderEncoder().wrap(buffer, 0).schemaId(1);
        assertRequestRejected(DecodeResult.WRONG_SCHEMA, buffer.capacity());
        assertAnswerRejected(DecodeResult.WRONG_SCHEMA, buffer.capacity());
    }

    @Test
    void rejectsMoreMatchesThanAnAnswerCanHold() throws IllegalAccessException {
        answers.encode(answer(1), buffer, 0);
        buffer.putByte(8 + QuoteAnswerDecoder.BLOCK_LENGTH + 2, (byte) (RfqAnswer.MAX_MATCHES + 1));
        assertAnswerRejected(DecodeResult.TOO_MANY_LEVELS, buffer.capacity());

        RfqAnswer tooMany = answer(1);
        tooMany.matchCount = RfqAnswer.MAX_MATCHES + 1;
        assertThrows(IllegalArgumentException.class, () -> answers.encode(tooMany, buffer, 0));
    }

    /** A value of 257 must not arrive as 1. */
    @Test
    void whatDoesNotFitInAByteIsStillABadRequestWhenItArrives() {
        for (int wrong : new int[] {256 + Side.BUY.id, -255, 255, 1_000}) {
            RfqRequest sent = request();
            sent.side = wrong;
            assertEquals(RfqReason.SIDE, afterTheWire(sent).check(PairRegistry.DEFAULT));
            sent = request();
            sent.maxResults = wrong;
            assertEquals(RfqReason.MAX_RESULTS, afterTheWire(sent).check(PairRegistry.DEFAULT));
        }
    }

    private RfqRequest afterTheWire(RfqRequest sent) {
        RfqRequest received = new RfqRequest();
        requests.encode(sent, buffer, 0);
        assertEquals(DecodeResult.OK, requests.decode(buffer, 0, RfqRequestCodec.ENCODED_LENGTH, received));
        return received;
    }

    @Test
    void checksEveryFieldOfARequest() {
        assertCheck(RfqReason.NONE, request -> { });
        assertCheck(RfqReason.NONE, request -> {
            request.pairId = 28;
            request.baseCurrency = CurrencyCode.NONE;
        });
        assertCheck(RfqReason.NONE, request -> request.baseCurrency = CurrencyCode.NONE);
        assertCheck(RfqReason.PAIR, request -> request.pairId = -1);
        assertCheck(RfqReason.PAIR, request -> request.pairId = 29);
        assertCheck(RfqReason.BASE_CURRENCY, request -> request.pairId = 1);
        assertCheck(RfqReason.BASE_CURRENCY, request -> request.baseCurrency = CurrencyCode.of("JPY"));
        assertCheck(RfqReason.BASE_CURRENCY, request -> request.baseCurrency = -1);
        assertCheck(RfqReason.SIDE, request -> request.side = 0);
        assertCheck(RfqReason.SIDE, request -> request.side = 4);
        assertCheck(RfqReason.AMOUNT, request -> request.amount = 0);
        assertCheck(RfqReason.AMOUNT, request -> request.amount = Long.MIN_VALUE);
        assertCheck(RfqReason.SPREAD, request -> request.maxSpreadMilliBps = -1);
        assertCheck(RfqReason.AGE, request -> request.maxQuoteAgeMillis = -1);
        assertCheck(RfqReason.MAX_RESULTS, request -> request.maxResults = 0);
        assertCheck(RfqReason.MAX_RESULTS, request -> request.maxResults = 11);
    }

    private static void assertCheck(RfqReason expected, Consumer<RfqRequest> edit) {
        RfqRequest request = request();
        edit.accept(request);
        assertEquals(expected, request.check(PairRegistry.DEFAULT));
    }

    @Test
    void theIdsOnTheWireAreTheOnesInTheContract() {
        for (RfqStatus status : RfqStatus.values()) {
            assertTrue(RfqStatus.isKnown(status.id));
            assertEquals(status, RfqStatus.of(status.id));
        }
        for (RfqReason reason : RfqReason.values()) {
            assertTrue(RfqReason.isKnown(reason.id));
            assertEquals(reason, RfqReason.of(reason.id));
        }
        assertFalse(RfqStatus.isKnown(0) || RfqStatus.isKnown(8) || RfqReason.isKnown(-1) || RfqReason.isKnown(9));
        assertEquals("EUR", CurrencyCode.text(CurrencyCode.of("EUR")));
        assertThrows(IllegalArgumentException.class, () -> CurrencyCode.of("eur"));
    }

    @Test
    void allocatesNothingOnceWarm() {
        RfqRequest request = request();
        RfqAnswer answer = answer(RfqAnswer.MAX_MATCHES);
        RfqRequest receivedRequest = new RfqRequest();
        RfqAnswer receivedAnswer = new RfqAnswer();
        long allocated = Allocations.onceWarm(() -> {
            for (int i = 0; i < 50_000; i++) {
                requests.encode(request, buffer, 0);
                requests.decode(buffer, 0, RfqRequestCodec.ENCODED_LENGTH, receivedRequest);
                answers.decode(buffer, 0, answers.encode(answer, buffer, 0), receivedAnswer);
                receivedRequest.check(PairRegistry.DEFAULT);
            }
        });
        assertTrue(allocated < 50_000, "allocated " + allocated + " bytes");
    }

    private void assertRequestRejected(DecodeResult expected, int length) throws IllegalAccessException {
        RfqRequest target = request();
        assertEquals(expected, requests.decode(buffer, 0, length, target), "length " + length);
        assertSame(request(), target, 0);
    }

    private void assertAnswerRejected(DecodeResult expected, int length) throws IllegalAccessException {
        RfqAnswer target = answer(4);
        assertEquals(expected, answers.decode(buffer, 0, length, target), "length " + length);
        assertSame(answer(4), target, 4);
    }

    private static RfqRequest request() {
        RfqRequest request = new RfqRequest();
        request.requestId = Long.MIN_VALUE + 1;
        request.clientId = 4_999;
        request.baseCurrency = CurrencyCode.of("EUR");
        request.side = Side.TWO_WAY.id;
        request.amount = 25_000_000_000L;
        request.maxSpreadMilliBps = 1_500;
        request.maxQuoteAgeMillis = 250;
        request.maxResults = 10;
        return request;
    }

    /** Every field, and every entry of every array, has a value of its own. */
    private static RfqAnswer answer(int matches) {
        RfqAnswer answer = new RfqAnswer();
        answer.requestId = -1;
        answer.clientId = 2;
        answer.instanceId = 3;
        answer.status = RfqStatus.QUOTED.id;
        answer.reason = RfqReason.SPREAD.id;
        answer.clientRevision = Long.MAX_VALUE;
        answer.startTimeNanos = -5;
        answer.sendTimeNanos = 6;
        answer.matchCount = matches;
        for (int i = 0; i < matches; i++) {
            answer.pairIds[i] = 10 + i;
            answer.volumes[i] = 10_000_000_000L + i;
            answer.bids[i] = 20_000_000_000L + i;
            answer.asks[i] = 30_000_000_000L + i;
            answer.quoteSequences[i] = 40_000_000_000L + i;
            answer.configRevisions[i] = 50_000_000_000L + i;
            answer.newestSourceTimeNanos[i] = i == 1 ? RfqAnswer.UNKNOWN_TIME : 60_000_000_000L + i;
            answer.newestReceiveTimeNanos[i] = 70_000_000_000L + i;
            answer.quoteSendTimeNanos[i] = 80_000_000_000L + i;
            answer.storeTimeNanos[i] = 90_000_000_000L + i;
            answer.heldNanos[i] = 100_000_000_000L + i;
        }
        return answer;
    }

    /** By reflection, so that a field added later and forgotten in the codec fails here. */
    private static void assertSame(Object expected, Object actual, int entries) throws IllegalAccessException {
        for (Field field : expected.getClass().getFields()) {
            if (Modifier.isStatic(field.getModifiers())) {
                continue;
            }
            Object value = field.get(expected);
            if (!value.getClass().isArray()) {
                assertEquals(value, field.get(actual), field.getName());
                continue;
            }
            for (int i = 0; i < entries; i++) {
                assertEquals(Array.get(value, i), Array.get(field.get(actual), i), field.getName() + " " + i);
            }
        }
    }
}
