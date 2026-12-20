package org.starquake.rfqload;

import io.aeron.Aeron;
import io.aeron.ExclusivePublication;
import io.aeron.driver.MediaDriver;
import org.agrona.concurrent.UnsafeBuffer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.starquake.codec.ClientQuote;
import org.starquake.codec.ClientQuoteCodec;
import org.starquake.config.ClientListState;
import org.starquake.config.ClientListStateCodec;
import org.starquake.config.ClientRecord;
import org.starquake.config.ClientRecordCodec;
import org.starquake.config.ClientStreams;
import org.starquake.config.Overlay;
import org.starquake.refdata.ClientTier;
import org.starquake.refdata.PairRegistry;
import org.starquake.rfq.QuoteMatcher;
import org.starquake.rfq.RfqAnswer;
import org.starquake.rfq.RfqRequest;
import org.starquake.rfq.RfqStatus;
import org.starquake.runtime.LowLatency;

import java.util.SplittableRandom;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

@Timeout(30)
class AnswerCheckerTest {
    private static final int GOLD = ClientTier.GOLD.id;
    private static final int CLIENT = 42;
    private static final long TICK = 1_000;

    private final MediaDriver driver = MediaDriver.launch(LowLatency.driverContext().ipcTermBufferLength(1 << 16));
    private final Aeron aeron = Aeron.connect(new Aeron.Context().aeronDirectoryName(driver.aeronDirectoryName()));
    private final UnsafeBuffer buffer = new UnsafeBuffer(new byte[2_048]);
    private final ExclusivePublication[] tiers = new ExclusivePublication[ClientTier.COUNT];
    private final ExclusivePublication config = aeron.addExclusivePublication("aeron:ipc", ClientStreams.RECORDS_STREAM_ID);
    private final QuoteMatcher service = new QuoteMatcher(PairRegistry.DEFAULT);
    private final RfqRequest request = new RfqRequest();
    private final AnswerChecker.Result result = new AnswerChecker.Result();
    private AnswerChecker checker;
    private long now = 10_000_000_000L;

    @BeforeEach
    void start() {
        for (int tier = 1; tier < ClientTier.COUNT; tier++) {
            tiers[tier] = aeron.addExclusivePublication("aeron:ipc", ClientTier.of(tier).streamId);
        }
        checker = new AnswerChecker(aeron, "aeron:ipc", "aeron:ipc", 1);
        checker.countIn(result);
        request.clientId = CLIENT;
        request.pairId = 1;
        request.amount = 1_000_000;
        request.side = 1;
        request.maxResults = 4;
    }

    @AfterEach
    void stop() {
        aeron.close();
        driver.close();
    }

    @Test
    void itsOwnArithmeticAgreesWithTheServices() {
        SplittableRandom random = new SplittableRandom(6);
        for (int i = 1; i <= 2_000; i++) {
            ClientRecord record = record(i, random.nextInt(-50, 201), random.nextInt(-100, 101), random.nextInt(1, 60));
            long bid = 100_000 * TICK + random.nextInt(1_000) * TICK;
            ClientQuote quote = quote(i, bid, bid + random.nextInt(1, 80) * TICK);
            send(record);
            send(quote);
            checker.onAnswer(request, answer(record, quote), now);
            drain();
        }
        assertEquals(2_000, result.right, result.examples.toString());
        assertEquals(0, result.wrong);
    }

    @Test
    void theOldOrTheNewRecordIsRightAndAMixtureIsNot() {
        ClientRecord old = record(1, 10, 0, 1);
        ClientRecord changed = record(2, 20, 7, 1);
        ClientQuote quote = quote(1, 100_000 * TICK, 100_004 * TICK);
        send(old);
        send(changed);
        send(quote);
        checker.onAnswer(request, answer(old, quote), now);
        checker.onAnswer(request, answer(changed, quote), now);
        drain();
        assertEquals(2, result.right);

        // The new markup with the old skew, under either revision.
        for (long revision = 1; revision <= 2; revision++) {
            RfqAnswer half = answer(record(revision, 20, 0, 1), quote);
            checker.onAnswer(request, half, now);
        }
        // And the right price with the wrong revision.
        RfqAnswer mislabelled = answer(old, quote);
        mislabelled.clientRevision = 2;
        checker.onAnswer(request, mislabelled, now);
        drain();
        assertEquals(2, result.right);
        assertEquals(3, result.wrong);
        assertTrue(result.examples.getFirst().contains("client 42 revision 1"), result.examples.toString());
    }

    @Test
    void aPriceThatWasMeantForAnotherTierIsWrong() {
        ClientRecord record = record(1, 0, 0, 1);
        ClientQuote platinum = quote(1, 100_001 * TICK, 100_003 * TICK);
        platinum.tierId = ClientTier.PLATINUM.id;
        ClientQuote gold = quote(1, 100_000 * TICK, 100_004 * TICK);
        gold.sendTimeNanos += 200;
        send(record);
        send(platinum);
        send(gold);
        RfqAnswer answer = answer(record, gold);
        answer.bids[0] = platinum.bids[0];
        answer.asks[0] = platinum.asks[0];
        answer.quoteSendTimeNanos[0] = platinum.sendTimeNanos;
        checker.onAnswer(request, answer, now);
        // Also if Gold has had no quote of that number.
        answer.quoteSequences[0] = 2;
        checker.onAnswer(request, answer, now);
        drain();
        assertEquals(2, result.wrong, result.toJson());
        assertEquals(0, result.unknown());
        assertTrue(result.examples.getFirst().contains("a price for Platinum, and the client is Gold"),
                result.examples.toString());
    }

    @Test
    void theNumberOfAnotherQuoteIsWrong() {
        ClientRecord record = record(1, 0, 0, 1);
        ClientQuote first = quote(1, 100_000 * TICK, 100_004 * TICK);
        ClientQuote second = quote(2, 100_000 * TICK, 100_004 * TICK);
        send(record);
        send(first);
        send(second);
        // Both as they were sent, and even at the same price.
        RfqAnswer swapped = answer(record, first);
        swapped.quoteSequences[0] = 2;
        checker.onAnswer(request, swapped, now);
        // A time at which the only engine there has been sent nothing.
        RfqAnswer noSuchTime = answer(record, first);
        noSuchTime.quoteSendTimeNanos[0] -= 5;
        checker.onAnswer(request, noSuchTime, now);
        drain();
        assertEquals(2, result.wrong, result.toJson());
        assertTrue(result.examples.getFirst().contains("that is quote 1"), result.examples.toString());
    }

    @Test
    void aPriceTooOldToBeHonestIsWrongEvenIfItsQuoteIsForgotten() {
        ClientRecord record = record(1, 0, 0, 1);
        send(record);
        ClientQuote old = quote(1, 100_000 * TICK, 100_004 * TICK);
        // Never sent to the checker, as if it had been replaced by later ones long ago.
        RfqAnswer stuck = answer(record, old);
        stuck.startTimeNanos = old.sendTimeNanos + AnswerChecker.MAX_SENT_AGO_NANOS;
        stuck.storeTimeNanos[0] = stuck.startTimeNanos - 1;
        checker.onAnswer(request, stuck, now);
        // The service must not use what it has not heard for 2.5 s, whatever the engine's clock says.
        RfqAnswer silent = answer(record, old);
        silent.quoteSendTimeNanos[0] = RfqAnswer.UNKNOWN_TIME;
        silent.startTimeNanos = silent.storeTimeNanos[0] + AnswerChecker.SILENT_NANOS;
        checker.onAnswer(request, silent, now);
        drain();
        assertEquals(2, result.wrong, result.toJson());
        assertTrue(result.examples.getFirst().contains("sent 3000 ms before the request"), result.examples.toString());

        // A nanosecond younger, and all that we can say is that we have not heard it.
        stuck.startTimeNanos--;
        silent.startTimeNanos--;
        checker.onAnswer(request, stuck, now);
        checker.onAnswer(request, silent, now);
        drain();
        assertEquals(2, result.wrong, result.examples.toString());
        assertEquals(2, result.unknownQuote);
    }

    @Test
    void whatItHasNotHeardOfItCannotJudge() {
        ClientRecord record = record(1, 0, 0, 1);
        ClientQuote first = quote(1, 100_000 * TICK, 100_004 * TICK);
        send(record);
        send(first);
        checker.onAnswer(request, answer(record, quote(3, 100_000 * TICK, 100_004 * TICK)), now);
        checker.onAnswer(request, answer(record(9, 0, 0, 1), first), now);
        drain();
        assertEquals(1, result.unknownQuote);
        assertEquals(1, result.unknownRecord);

        // After the engine was started again, its first quote replaces the old first one. That one may still be in an answer.
        ExclusivePublication secondEngine = aeron.addExclusivePublication("aeron:ipc", ClientTier.of(GOLD).streamId);
        ClientQuote again = quote(1, 100_007 * TICK, 100_009 * TICK);
        again.sendTimeNanos += 50;
        offer(secondEngine, new ClientQuoteCodec().encode(again, buffer, 0));
        RfqAnswer ofTheOldOne = answer(record, first);
        // Its stream may take a moment to reach us.
        while (result.unknownEngine == 0) {
            checker.onAnswer(request, ofTheOldOne, now);
            drain();
            assertEquals(0, result.wrong, result.examples.toString());
        }
    }

    @Test
    void aClientThatIsOffOrAsksForTooMuchMustGetNoPrice() {
        ClientRecord off = record(1, 0, 0, 1);
        ClientQuote quote = quote(1, 100_000 * TICK, 100_004 * TICK);
        RfqAnswer answer = answer(off, quote);
        off.own(1).enabled = false;
        send(off);
        send(quote);
        checker.onAnswer(request, answer, now);
        ClientRecord small = record(2, 0, 0, 1);
        RfqAnswer tooMuch = answer(small, quote);
        small.own(1).maxAmount = 999_999;
        send(small);
        checker.onAnswer(request, tooMuch, now);
        drain();
        assertEquals(2, result.wrong);
    }

    @Test
    void aMuchOlderPriceThanTheStreamHadIsOutdated() {
        ClientRecord record = record(1, 0, 0, 1);
        send(record);
        ClientQuote used = quote(1, 100_000 * TICK, 100_004 * TICK);
        send(used);
        ClientQuote newer = quote(2, 100_001 * TICK, 100_004 * TICK);
        newer.sendTimeNanos = now + 1_000;
        send(newer);
        RfqAnswer inTime = answer(record, used);
        inTime.startTimeNanos = newer.sendTimeNanos + AnswerChecker.OUTDATED_NANOS - 1;
        checker.onAnswer(request, inTime, now);
        drain();
        assertEquals(0, result.outdated);
        RfqAnswer late = answer(record, used);
        late.startTimeNanos = newer.sendTimeNanos + AnswerChecker.OUTDATED_NANOS;
        checker.onAnswer(request, late, now);
        drain();
        assertEquals(1, result.outdated);
        assertEquals(2, result.right);
    }

    @Test
    void itIsReadyWhenItKnowsAllClients() {
        ClientListState state = new ClientListState();
        state.clientCount = 1;
        new ClientListStateCodec().encode(state, buffer, 0);
        offer(config, ClientListStateCodec.ENCODED_LENGTH);
        drain();
        assertFalse(checker.isReady());
        assertEquals(0, checker.tierOf(CLIENT));
        send(record(1, 0, 0, 1));
        while (!checker.isReady()) {
            checker.doWork(now);
            Thread.onSpinWait();
        }
        assertEquals(GOLD, checker.tierOf(CLIENT));
    }

    /** The overlay under test is the pair's own. The general one would give another price. */
    private static ClientRecord record(long revision, int markup, int skew, int minSpread) {
        ClientRecord record = new ClientRecord();
        record.clientId = CLIENT;
        record.tierId = GOLD;
        record.revision = revision;
        record.maxRequestsPerSecond = 10;
        set(record.general, 3, 3, 3);
        set(record.own(1), markup, skew, minSpread);
        return record;
    }

    private static void set(Overlay overlay, int markup, int skew, int minSpread) {
        overlay.enabled = true;
        overlay.markupTicks = markup;
        overlay.skewTicks = skew;
        overlay.minSpreadTicks = minSpread;
        overlay.maxAmount = 25_000_000;
    }

    private ClientQuote quote(long sequence, long bid, long ask) {
        ClientQuote quote = new ClientQuote();
        quote.sequence = sequence;
        quote.tierId = GOLD;
        quote.pairId = 1;
        quote.sendTimeNanos = now - 10_000 + sequence;
        quote.bandCount = 1;
        quote.volumes[0] = 5_000_000;
        quote.bids[0] = bid;
        quote.asks[0] = ask;
        return quote;
    }

    /** As the real service would answer. */
    private RfqAnswer answer(ClientRecord record, ClientQuote quote) {
        RfqAnswer answer = new RfqAnswer();
        assertTrue(service.onQuote(GOLD, 1, quote, now));
        service.answer(request, record, now, answer);
        assertEquals(RfqStatus.QUOTED.id, answer.status);
        answer.clientId = CLIENT;
        answer.clientRevision = record.revision;
        answer.startTimeNanos = now;
        return answer;
    }

    /** Takes in everything that was sent, then checks what is due. */
    private void drain() {
        while (checker.doWork(now) > 0) {
            Thread.onSpinWait();
        }
        now += AnswerChecker.WAIT_NANOS;
        while (checker.hasWaiting()) {
            checker.doWork(now);
        }
    }

    private void send(ClientQuote quote) {
        offer(tiers[quote.tierId], new ClientQuoteCodec().encode(quote, buffer, 0));
    }

    private void send(ClientRecord record) {
        offer(config, new ClientRecordCodec().encode(record, buffer, 0));
    }

    private void offer(ExclusivePublication to, int length) {
        while (to.offer(buffer, 0, length) < 0) {
            checker.doWork(now);
            Thread.onSpinWait();
        }
    }
}
