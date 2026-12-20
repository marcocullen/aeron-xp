package org.starquake.rfqload;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.aeron.Aeron;
import io.aeron.driver.MediaDriver;
import org.agrona.concurrent.UnsafeBuffer;
import org.agrona.concurrent.status.CountersManager;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.starquake.refdata.CurrencyCode;
import org.starquake.rfq.FakeRfqService;
import org.starquake.rfq.RfqAnswer;
import org.starquake.rfq.RfqChannels;
import org.starquake.rfq.RfqClientCounters;
import org.starquake.rfq.RfqRequest;
import org.starquake.rfq.RfqStatus;

import java.nio.ByteBuffer;
import java.util.List;
import java.util.SplittableRandom;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The clock moves only when the test says so, so a stall is exactly as long as it should be. */
@Timeout(30)
class LoadAgentTest {
    private static final long MILLI = TimeUnit.MILLISECONDS.toNanos(1);
    private static final int CONNECTIONS = 3;

    private final FakeRfqService one = new FakeRfqService(1);
    private final FakeRfqService two = new FakeRfqService(2);
    private final MediaDriver driver = MediaDriver.launch(RfqChannels.driverContext());
    private final Aeron aeron = Aeron.connect(new Aeron.Context().aeronDirectoryName(driver.aeronDirectoryName()));
    private final RfqClientCounters counters = new RfqClientCounters(new CountersManager(
            new UnsafeBuffer(ByteBuffer.allocateDirect(16 * 1024)), new UnsafeBuffer(ByteBuffer.allocateDirect(4 * 1024))));
    private long now = 1_000_000;
    /** Of the clock. Our own lateness is at most this. */
    private long step = MILLI / 4;
    private LoadAgent agent;
    private PhaseResult result;

    @AfterEach
    void stop() {
        aeron.close();
        driver.close();
        one.close();
        two.close();
    }

    @Test
    void aStallOfTheServiceIsInTheTimeOfAllThatWereDueInTheMeantime() {
        start(1_000);
        runUntil(500);
        // For 100 ms nobody answers. The requests go out all the same.
        long sentBefore = result.sent;
        long heardBefore = result.answered();
        for (int i = 0; i < 400; i++) {
            now += step;
            agent.doWork();
        }
        assertEquals(100, result.sent - sentBefore, 35, "requests go out on time, answered or not");
        assertEquals(heardBefore, result.answered());
        runUntil(1_000);
        finish();

        // About 100 of them waited, from 0 to 100 ms, so about 50 for more than 50 ms.
        assertEquals(100 * MILLI, result.fromTimetable.max(), 2 * MILLI);
        long over50 = result.fromTimetable.histogram.getCountBetweenValues(50 * MILLI, 200 * MILLI);
        assertEquals(50, over50, 25);
        assertTrue(result.lateness.max() <= step + step / 100, "we were not late ourselves");
        assertEquals(PhaseResult.GaveWay.SERVICE, result.gaveWay());
        assertTrue(result.isRight(), result.summary());
    }

    @Test
    void aStallOfOurOwnIsInTheTimetableAndNotInTheRoundTrip() {
        start(1_000);
        runUntil(500);
        now += 100 * MILLI;
        runUntil(1_000);
        finish();

        assertEquals(1_000, result.sent, "what was missed is sent late, not left out");
        assertEquals(100 * MILLI, result.lateness.max(), 5 * MILLI);
        assertTrue(result.fromTimetable.max() >= result.lateness.max());
        assertTrue(result.fromSend.max() <= 2 * MILLI, "the service did nothing wrong: " + result.fromSend.max());
        assertEquals(PhaseResult.GaveWay.SIMULATOR, result.gaveWay());
        assertTrue(result.isRight(), result.summary());
    }

    @Test
    void everyRequestIsAccountedForWhateverTheServicesDo() throws Exception {
        step = 5 * MILLI;
        SplittableRandom random = new SplittableRandom(4);
        for (FakeRfqService service : List.of(one, two)) {
            service.behaviour = (asked, session) -> {
                switch (random.nextInt(8)) {
                    case 0 -> {
                        // Silence.
                    }
                    case 1 -> session.send(service.answer(asked, RfqStatus.BUSY));
                    case 2 -> session.send(service.answer(asked, RfqStatus.NOT_READY));
                    case 3 -> session.send(service.answer(asked, RfqStatus.NO_MATCH));
                    default -> session.send(service.quoted(asked));
                }
            };
        }
        start(2_000);
        runUntil(1_000);
        finish();

        assertTrue(result.isAccountedFor() && result.isRight(), result.summary());
        assertEquals(2_000, result.due);
        assertEquals(2_000, result.answered() + result.unanswered);
        assertTrue(result.unanswered > 0 && result.secondAttempts > result.unanswered && result.timeouts > 0);
        assertTrue(result.answers(RfqStatus.BUSY) > 0 && result.answers(RfqStatus.NO_MATCH) > 0
                && result.answers(RfqStatus.NOT_READY) > 0);

        JsonNode json = new ObjectMapper().readTree(result.toJson());
        long sum = json.get("unanswered").asLong();
        for (JsonNode count : json.get("answers")) {
            sum += count.asLong();
        }
        assertEquals(json.get("due").asLong(), sum + json.get("notSent").asLong());
        assertTrue(json.get("accountedFor").asBoolean());
    }

    @Test
    void answersAboutSomethingElseAreFound() {
        one.behaviour = two.behaviour = (asked, session) -> {
            RfqAnswer answer = one.quoted(asked);
            // The client library cannot see this: the ids are right.
            answer.pairIds[0] = answer.pairIds[0] % 28 + 1;
            session.send(answer);
        };
        start(100);
        runUntil(1_000);
        finish();
        assertTrue(result.wrong > 50, result.summary());
        assertTrue(result.isAccountedFor());
        assertFalse(result.isRight());
    }

    @Test
    void anAnswerSentTwiceIsFound() {
        one.behaviour = two.behaviour = (asked, session) -> {
            session.send(one.quoted(asked));
            session.send(one.quoted(asked));
        };
        start(100);
        runUntil(1_000);
        finish();
        await(() -> counters.duplicate.get() == 100);
        agent.finish();
        assertEquals(100, result.answered());
        assertFalse(result.isRight());
    }

    @Test
    void oneThatIsMissingIsAMismatch() {
        step = 5 * MILLI;
        one.behaviour = two.behaviour = (asked, session) -> { };
        start(10);
        runUntil(1_000);
        await(agent::hasAllSent);
        agent.finish();
        assertTrue(result.lost > 0);
        assertFalse(result.isAccountedFor());
    }

    @Test
    void anAnswerMustFitTheRequest() {
        RfqRequest asked = new RfqRequest();
        asked.clientId = 5;
        asked.baseCurrency = CurrencyCode.of("GBP");
        asked.amount = 1_000_000;
        asked.maxResults = 2;
        asked.maxSpreadMilliBps = 100;
        asked.maxQuoteAgeMillis = 10;
        // The fake picks a pair with that base currency, a tenth of a basis point wide.
        assertEquals(2, one.quoted(asked).pairIds[0]);
        assertTrue(LoadAgent.fits(asked, one.quoted(asked)), "exactly the widest allowed");
        assertFalse(LoadAgent.fits(asked, changed(asked, answer -> answer.asks[0]++)), "wider");
        assertFalse(LoadAgent.fits(asked, changed(asked, answer -> answer.pairIds[0] = 1)), "EUR is not GBP");
        assertFalse(LoadAgent.fits(asked, changed(asked, answer -> answer.pairIds[0] = 29)), "no such pair");
        assertFalse(LoadAgent.fits(asked, changed(asked, answer -> answer.volumes[0]--)), "too small");
        assertFalse(LoadAgent.fits(asked, changed(asked, answer -> answer.clientId++)), "somebody else's");
        assertFalse(LoadAgent.fits(asked, changed(asked, answer -> answer.matchCount = 0)), "quoted without a price");
        assertTrue(LoadAgent.fits(asked, changed(asked, answer -> answer.startTimeNanos = 10 * MILLI)));
        assertFalse(LoadAgent.fits(asked, changed(asked, answer -> answer.startTimeNanos = 10 * MILLI + 1)), "too old");
    }

    private RfqAnswer changed(RfqRequest asked, Consumer<RfqAnswer> change) {
        RfqAnswer answer = one.quoted(asked);
        change.accept(answer);
        return answer;
    }

    private void start(int requests) {
        agent = new LoadAgent(aeron, List.of(one.at, two.at), LoadOptions.parse("clients=100", "rate=1000",
                "connections=" + CONNECTIONS), () -> now, counters, null);
        await(() -> agent.isConnected(2) && one.hasSessions(CONNECTIONS) && two.hasSessions(CONNECTIONS));
        result = new PhaseResult(new Phase("test", Phase.Focus.NORMAL, requests, 1_000 * MILLI, 0),
                new SplittableRandom(1));
        agent.start(result);
    }

    /** In small steps, with everything answered in each that can be. */
    private void runUntil(int millis) {
        while (now - result.startNanos < millis * MILLI) {
            now += step;
            agent.doWork();
            // In real time, because Aeron needs some. Not for ever, because some are never answered.
            long until = System.nanoTime() + 2 * MILLI;
            while (agent.isWaitingForAnswers() && System.nanoTime() - until < 0) {
                turn();
            }
        }
    }

    private void finish() {
        await(() -> {
            if (agent.isWaitingForAnswers()) {
                now += MILLI / 1_000;
            }
            return agent.isDone();
        });
        agent.finish();
    }

    private void turn() {
        one.serve();
        two.serve();
        agent.doWork();
    }

    private void await(BooleanSupplier condition) {
        while (!condition.getAsBoolean()) {
            turn();
            if (Thread.interrupted()) {
                throw new AssertionError("waited in vain");
            }
            Thread.onSpinWait();
        }
    }
}
