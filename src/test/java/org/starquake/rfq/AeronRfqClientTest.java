package org.starquake.rfq;

import io.aeron.Aeron;
import io.aeron.driver.MediaDriver;
import org.agrona.concurrent.NanoClock;
import org.agrona.concurrent.UnsafeBuffer;
import org.agrona.concurrent.status.CountersManager;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.starquake.Allocations;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.SplittableRandom;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Over real response channels, with instances that answer as told. Time moves only when the test says so, unless it is
 * real.
 */
@Timeout(30)
class AeronRfqClientTest {
    private static final long TIMEOUT = AeronRfqClient.DEFAULT_TIMEOUT_NANOS;

    /** What the listener heard about one ticket. The status is null if nobody answered. */
    private record Heard(RfqStatus status, int clientId, long amount, int instanceId, long roundTrip, int attempts) {
    }

    /** Those that take their turns. */
    private final List<FakeRfqService> services = new ArrayList<>();
    /** One that is stuck takes none, but must be closed. */
    private FakeRfqService stuck;
    private final MediaDriver driver = MediaDriver.launch(RfqChannels.driverContext()
            // So that an instance that is gone is noticed sooner than after 5 and 10 s.
            .publicationConnectionTimeoutNs(500_000_000).imageLivenessTimeoutNs(1_000_000_000));
    private final Aeron aeron = Aeron.connect(new Aeron.Context().aeronDirectoryName(driver.aeronDirectoryName()));
    private final RfqClientCounters counters = new RfqClientCounters(new CountersManager(
            new UnsafeBuffer(ByteBuffer.allocateDirect(16 * 1024)), new UnsafeBuffer(ByteBuffer.allocateDirect(4 * 1024))));
    private final Map<Long, Heard> heard = new HashMap<>();
    /** By the real clock. */
    private final Map<Long, Long> heardAt = new HashMap<>();
    private final RfqRequest request = new RfqRequest();
    private AeronRfqClient client;
    private long now = 5_000_000_000L;

    @AfterEach
    void stop() {
        aeron.close();
        driver.close();
        services.forEach(FakeRfqService::close);
        if (stuck != null) {
            stuck.close();
        }
    }

    @Test
    void everyRequestGetsItsOwnAnswerInWhateverOrderTheyCome() {
        FakeRfqService service = start(1, 1_024).getFirst();
        List<Runnable> answers = new ArrayList<>();
        service.behaviour = (asked, session) -> answers.add(() -> session.send(service.quoted(asked)));

        Map<Long, Long> amountByTicket = new HashMap<>();
        for (int i = 1; i <= 1_000; i++) {
            amountByTicket.put(ask(i, 1_000_000L + i), 1_000_000L + i);
        }
        await(() -> answers.size() == 1_000);
        Collections.shuffle(answers, new java.util.Random(1));
        answers.forEach(Runnable::run);
        await(() -> heard.size() == 1_000);

        assertEquals(amountByTicket.keySet(), heard.keySet());
        heard.forEach((ticket, answer) -> {
            assertEquals(amountByTicket.get(ticket), answer.amount);
            assertEquals(answer.amount - 1_000_000, answer.clientId);
            assertEquals(1, answer.attempts);
        });
    }

    @Test
    void whenTheInstanceFallsSilentThoseInFlightGoToTheOtherAndNewOnesGoThereAtOnce() {
        List<FakeRfqService> both = start(2, 64);
        FakeRfqService inUse = both.get(client.currentInstance());
        FakeRfqService other = both.get(1 - client.currentInstance());
        inUse.behaviour = (asked, session) -> { };

        long early = ask(1, 1);
        now += 100;
        long later = ask(2, 2);
        await(() -> inUse.requestCount == 2);
        now += TIMEOUT - 101;
        turnAll();
        assertEquals(0, counters.timeouts.get(), "one nanosecond to go");
        now += 1;
        await(() -> heard.containsKey(early));
        assertEquals(2, heard.get(early).attempts);
        assertEquals(0, heard.get(early).roundTrip, "the first attempt is not in it");
        assertTrue(!heard.containsKey(later), "its own time is not over");

        // No new request waits at the instance that failed.
        long next = ask(3, 3);
        await(() -> heard.containsKey(next));
        assertEquals(1, heard.get(next).attempts);
        assertEquals(2, inUse.requestCount);

        now += 100;
        await(() -> heard.containsKey(later));
        assertEquals(3, other.requestCount);
        assertEquals(1, counters.moves.get());
        // It stays, though nothing speaks against the first one any more.
        inUse.behaviour = (asked, session) -> session.send(inUse.quoted(asked));
        long last = ask(4, 4);
        await(() -> heard.containsKey(last));
        assertEquals(other.quoted(request).instanceId, heard.get(last).instanceId);
        assertAllAccountedFor();
    }

    @Test
    void aRequestTimesOutAlsoWhileOthersAreAnsweredInEveryTurn() throws InterruptedException {
        List<FakeRfqService> both = start(2, 1_024);
        FakeRfqService inUse = both.get(client.currentInstance());
        inUse.behaviour = (asked, session) -> {
            if (asked.amount != 13) {
                session.send(inUse.quoted(asked));
            }
        };
        long silent = ask(1, 13);
        for (int milli = 1; milli <= 250; milli++) {
            now += TimeUnit.MILLISECONDS.toNanos(1);
            long before = inUse.requestCount;
            ask(1, 1);
            while (inUse.requestCount == before) {
                inUse.serve();
                Thread.onSpinWait();
            }
            // So that the answer is there when we look.
            Thread.sleep(1);
            assertEquals(0, counters.timeouts.get());
            if (milli < 250) {
                client.doWork();
            }
        }
        client.doWork();
        assertEquals(1, counters.timeouts.get(), "at 250 ms, though there was an answer to read");
        await(() -> heard.containsKey(silent));
        assertEquals(2, heard.get(silent).attempts);
        assertEquals(1, counters.timeouts.get(), "and nothing else");
    }

    @Test
    void oneThatLosesSomeAnswersIsLeftThoughItSendsTheOthers() {
        List<FakeRfqService> both = start(2, 64);
        FakeRfqService losing = both.get(client.currentInstance());
        FakeRfqService good = both.get(1 - client.currentInstance());
        List<Runnable> held = new ArrayList<>();
        losing.behaviour = (asked, session) -> held.add(() -> session.send(losing.quoted(asked)));

        long lost = ask(1, 1);
        now += TIMEOUT / 2;
        long slow = ask(1, 2);
        await(() -> held.size() == 2);
        now += TIMEOUT / 2;
        await(() -> heard.containsKey(lost));
        // An answer in time, to something asked before it failed.
        held.getLast().run();
        await(() -> heard.containsKey(slow));
        assertEquals(1, heard.get(slow).attempts);

        long next = ask(1, 3);
        await(() -> heard.containsKey(next));
        assertEquals(2, good.requestCount, "the second attempt and the next one");
        assertEquals(1, heard.get(next).attempts);
        assertEquals(1, counters.moves.get());

        // And it does not go back for anything the first one still says.
        for (int i = 0; i < 10; i++) {
            int count = heard.size();
            ask(1, 4);
            await(() -> heard.size() > count);
        }
        assertEquals(2, losing.requestCount);
        assertEquals(1, counters.moves.get());
    }

    @Test
    void ifBothLoseAnswersItMovesAtMostOnceForEach() {
        List<FakeRfqService> both = start(2, 64);
        // Each loses every third request that it is sent first, and answers second attempts.
        both.forEach(service -> service.behaviour = (asked, session) -> {
            if (service.requestCount % 3 != 0) {
                session.send(service.quoted(asked));
            }
        });
        for (int i = 1; i <= 60; i++) {
            int all = i;
            ask(1, i);
            long lostBefore = both.getFirst().requestCount + both.getLast().requestCount;
            await(() -> {
                // Time moves only when there is nothing to come but a timeout.
                if (both.getFirst().requestCount + both.getLast().requestCount > lostBefore
                        && System.nanoTime() % 64 == 0) {
                    now += TIMEOUT / 1_000;
                }
                return heard.size() == all;
            });
        }
        assertTrue(counters.timeouts.get() > 5, counters.toString());
        assertTrue(counters.moves.get() <= counters.timeouts.get(), counters.toString());
        assertAllAccountedFor();
    }

    @Test
    void whenTheInstanceIsKilledUnderLoadEverythingIsAnsweredByTheOtherWithinASecond() {
        List<FakeRfqService> both = startWith(System::nanoTime, 2, 4_096);
        FakeRfqService inUse = both.get(client.currentInstance());

        // A request each 100 us, and after 200 ms the instance is gone with some of them in flight.
        Map<Long, Long> askedAt = new HashMap<>();
        long start = System.nanoTime();
        long killAt = start + 200_000_000;
        long stopAt = start + 800_000_000;
        boolean killed = false;
        for (long due = start; due < stopAt; due += 100_000) {
            while (System.nanoTime() < due) {
                turnAll();
            }
            if (!killed && due >= killAt) {
                killed = true;
                for (int i = 0; i < 50; i++) {
                    askedAt.put(ask(1 + i, 1_000), System.nanoTime());
                }
                inUse.close();
                services.remove(inUse);
            }
            askedAt.put(ask(7, 1_000), System.nanoTime());
        }
        assertTrue(!askedAt.containsKey(RfqClient.NOT_SENT), counters.toString());
        await(() -> heard.size() == askedAt.size());

        assertEquals(askedAt.keySet(), heard.keySet());
        long slowest = askedAt.keySet().stream().mapToLong(ticket -> heardAt.get(ticket) - askedAt.get(ticket)).max()
                .orElseThrow();
        assertTrue(slowest < TimeUnit.SECONDS.toNanos(1), "slowest answer after " + slowest + " ns");
        assertTrue(heard.values().stream().allMatch(answer -> answer.status == RfqStatus.QUOTED), "all answered");
        assertTrue(heard.values().stream().filter(answer -> answer.attempts == 2).count() >= 50, "those in flight");
        assertAllAccountedFor();
    }

    @Test
    void answersThatShouldNotComeReachNobody() {
        List<FakeRfqService> both = start(2, 64);
        FakeRfqService service = both.get(client.currentInstance());
        List<RfqRequest> asked = new ArrayList<>();
        List<FakeRfqService.Session> sessions = new ArrayList<>();
        service.behaviour = (one, session) -> {
            asked.add(one);
            sessions.add(session);
        };
        long first = ask(1, 100);
        long second = ask(2, 200);
        await(() -> asked.size() == 2);
        FakeRfqService.Session session = sessions.getFirst();

        // Ids that were never given out, and the id of one request with the client of the other.
        for (long id : new long[]{0, -1, 5, asked.getLast().requestId + 1_000, Long.MAX_VALUE, Long.MIN_VALUE}) {
            RfqAnswer stray = service.quoted(asked.getFirst());
            stray.requestId = id;
            session.send(stray);
        }
        RfqAnswer mixedUp = service.quoted(asked.getFirst());
        mixedUp.clientId = 2;
        session.send(mixedUp);
        await(() -> counters.wrong.get() == 7);
        assertTrue(heard.isEmpty());

        // A status from the future cannot be passed on.
        RfqAnswer unknown = service.quoted(asked.getFirst());
        unknown.status = 99;
        session.send(unknown);
        await(() -> counters.malformed.get() == 1);

        // The right one, three times.
        for (int i = 0; i < 3; i++) {
            session.send(service.quoted(asked.getFirst()));
        }
        await(() -> counters.duplicate.get() == 2);
        assertEquals(Set.of(first), heard.keySet());
        assertEquals(100, heard.get(first).amount);

        // Too late: the other instance has been asked by now, and its answer counts.
        now += TIMEOUT;
        await(() -> heard.containsKey(second));
        assertEquals(2, heard.get(second).attempts);
        session.send(service.quoted(asked.get(1)));
        await(() -> counters.late.get() == 1);
        assertEquals(2, heard.size());
        assertAllAccountedFor();
    }

    @Test
    void anInstanceCannotAnswerWhatTheOtherWasAsked() {
        List<FakeRfqService> both = start(2, 64);
        FakeRfqService inUse = both.get(client.currentInstance());
        FakeRfqService other = both.get(1 - client.currentInstance());
        List<RfqRequest> asked = new ArrayList<>();
        List<FakeRfqService.Session> sessions = new ArrayList<>();
        inUse.behaviour = (one, session) -> asked.add(one);
        other.behaviour = (one, session) -> {
            asked.add(one);
            sessions.add(session);
        };
        long ticket = ask(1, 100);
        await(() -> asked.size() == 1);
        now += TIMEOUT;
        await(() -> asked.size() == 2);
        assertNotEquals(asked.get(0).requestId, asked.get(1).requestId, "a new id for the second attempt");
        long next = ask(1, 300);
        await(() -> asked.size() == 3);

        // To the first attempt, which went to the other one. The second attempt still waits.
        sessions.getFirst().send(other.quoted(asked.get(0)));
        await(() -> counters.late.get() == 1);
        assertTrue(heard.isEmpty());
        sessions.getFirst().send(other.quoted(asked.get(2)));
        sessions.getFirst().send(other.quoted(asked.get(1)));
        await(() -> heard.size() == 2);
        assertEquals(100, heard.get(ticket).amount);
        assertEquals(300, heard.get(next).amount);
    }

    @Test
    void oneThatIsNotReadyIsLeftAtOnce() {
        List<FakeRfqService> both = start(2, 64);
        FakeRfqService inUse = both.get(client.currentInstance());
        inUse.behaviour = (asked, session) -> session.send(inUse.answer(asked, RfqStatus.NOT_READY));

        long ticket = ask(1, 1);
        await(() -> heard.containsKey(ticket));
        assertEquals(RfqStatus.QUOTED, heard.get(ticket).status);
        assertEquals(2, heard.get(ticket).attempts);
        long next = ask(1, 1);
        await(() -> heard.containsKey(next));
        assertEquals(1, heard.get(next).attempts);
        assertEquals(1, inUse.requestCount);
        assertEquals(0, counters.timeouts.get());
        assertAllAccountedFor();
    }

    @Test
    void ifNoneIsReadyThatIsTheAnswerAndTheFirstToGetReadyIsUsed() {
        List<FakeRfqService> both = start(2, 64);
        both.forEach(service -> service.behaviour = (asked, session) ->
                session.send(service.answer(asked, RfqStatus.NOT_READY)));
        long ticket = ask(1, 1);
        await(() -> heard.containsKey(ticket));
        assertEquals(RfqStatus.NOT_READY, heard.get(ticket).status);
        assertEquals(2, heard.get(ticket).attempts);

        FakeRfqService ready = both.get(1 - client.currentInstance());
        ready.behaviour = (asked, session) -> session.send(ready.quoted(asked));
        long second = ask(1, 1);
        await(() -> heard.containsKey(second));
        assertEquals(RfqStatus.QUOTED, heard.get(second).status);
        long third = ask(1, 1);
        await(() -> heard.containsKey(third));
        assertEquals(1, heard.get(third).attempts, "it has shown that it works again");
        assertAllAccountedFor();
    }

    @Test
    void withOneInstanceThereIsOneAttempt() {
        FakeRfqService only = start(1, 64).getFirst();
        only.behaviour = (asked, session) -> session.send(only.answer(asked, RfqStatus.NOT_READY));
        long notReady = ask(1, 1);
        await(() -> heard.containsKey(notReady));
        assertEquals(new Heard(RfqStatus.NOT_READY, 1, 0, 1, 0, 1), heard.get(notReady));

        only.behaviour = (asked, session) -> { };
        long silent = ask(1, 1);
        await(() -> only.requestCount == 2);
        now += TIMEOUT;
        await(() -> heard.containsKey(silent));
        assertEquals(new Heard(null, 0, 0, 0, 0, 1), heard.get(silent));
        assertAllAccountedFor();
    }

    @Test
    void ifBothAreSilentThereIsNoAnswerAfterTwoAttempts() {
        List<FakeRfqService> both = start(2, 64);
        both.forEach(service -> service.behaviour = (asked, session) -> { });
        long ticket = ask(1, 1);
        now += TIMEOUT;
        await(() -> counters.secondAttempts.get() == 1);
        now += TIMEOUT - 1;
        turnAll();
        assertTrue(heard.isEmpty());
        now += 1;
        await(() -> heard.containsKey(ticket));
        assertEquals(new Heard(null, 0, 0, 0, 0, 2), heard.get(ticket));
        assertEquals(2, counters.timeouts.get());
        await(() -> both.stream().allMatch(service -> service.requestCount == 1));
        assertAllAccountedFor();
    }

    @Test
    void aBurstLargerThanTheWindowIsKeptAndSentInOrder() {
        FakeRfqService service = start(1, 8_192).getFirst();
        List<Long> amounts = new ArrayList<>();
        service.behaviour = (asked, session) -> {
            amounts.add(asked.amount);
            session.send(service.quoted(asked));
        };
        for (int i = 1; i <= 8_000; i++) {
            assertNotEquals(RfqClient.NOT_SENT, ask(1, i));
        }
        assertTrue(counters.backPressured.get() > 1_000, "the test needs more than fits: " + counters.backPressured.get());
        await(() -> heard.size() == 8_000);
        assertEquals(IntStream.rangeClosed(1, 8_000).mapToObj(Long::valueOf).toList(), amounts);
        assertAllAccountedFor();
    }

    /** Client and service take turns on one thread here. The service must not wait in its turn for the client to read. */
    @Test
    void moreAnswersThanFitInTheStreamWaitWithoutStoppingTheService() {
        FakeRfqService service = start(1, 8_192).getFirst();
        for (int i = 1; i <= 4_000; i++) {
            ask(1, i);
        }
        // 512 KB of answers. 128 KB fit in the window and 256 KB in half a term, and the client reads none of them yet.
        while (service.requestCount < 4_000) {
            service.serve();
            if (Thread.interrupted()) {
                throw new AssertionError("only " + service.requestCount + " requests served");
            }
        }
        assertEquals(0, heard.size());
        await(() -> heard.size() == 4_000);
        assertAllAccountedFor();
    }

    @Test
    void whatNeverWentOutBecauseOfBackPressureIsAskedElsewhere() {
        List<FakeRfqService> both = start(2, 8_192);
        stuck = both.get(client.currentInstance());
        // It is there, but it does not read, so the window stays shut.
        services.remove(stuck);
        for (int i = 1; i <= 8_000; i++) {
            ask(1, i);
        }
        assertTrue(counters.backPressured.get() > 1_000, counters.toString());
        now += TIMEOUT;
        await(() -> heard.size() == 8_000);
        assertTrue(heard.values().stream().allMatch(answer -> answer.status == RfqStatus.QUOTED));
        assertAllAccountedFor();
    }

    @Test
    void itTakesNoMoreThanItHasRoomFor() {
        FakeRfqService service = start(1, 5).getFirst();
        List<Runnable> answers = new ArrayList<>();
        service.behaviour = (asked, session) -> answers.add(() -> session.send(service.quoted(asked)));
        for (int i = 0; i < 8; i++) {
            assertNotEquals(RfqClient.NOT_SENT, ask(1, 1), "5 is rounded up to 8");
        }
        assertEquals(RfqClient.NOT_SENT, ask(1, 1));
        assertEquals(1, counters.tooManyInFlight.get());
        await(() -> answers.size() == 8);
        answers.getLast().run();
        await(() -> heard.size() == 1);
        assertNotEquals(RfqClient.NOT_SENT, ask(1, 1));
        assertEquals(RfqClient.NOT_SENT, ask(1, 1));
    }

    @Test
    void withoutAnyConnectionNothingIsSent() {
        start(2, 64);
        services.forEach(FakeRfqService::close);
        services.clear();
        await(() -> client.connectedInstances() == 0);
        assertEquals(RfqClient.NOT_SENT, ask(1, 1));
        assertEquals(1, counters.notConnected.get());
        assertEquals(0, counters.asked.get());
    }

    @Test
    void anInstanceThatWasStartedAgainIsUsedWhenTheOtherFails() {
        List<FakeRfqService> both = start(2, 64);
        int firstIndex = client.currentInstance();
        FakeRfqService first = both.get(firstIndex);
        FakeRfqService second = both.get(1 - firstIndex);
        first.close();
        services.remove(first);
        await(() -> client.connectedInstances() == 1);
        long moved = ask(1, 1);
        await(() -> heard.containsKey(moved));
        assertEquals(1, heard.get(moved).attempts);

        FakeRfqService again = new FakeRfqService(firstIndex + 1, first.at);
        services.add(again);
        await(() -> client.connectedInstances() == 2 && again.hasSessions(1));
        second.close();
        services.remove(second);
        await(() -> client.connectedInstances() == 1);
        long back = ask(1, 1);
        await(() -> heard.containsKey(back));
        assertEquals(new Heard(RfqStatus.QUOTED, 1, 1, firstIndex + 1, 0, 1), heard.get(back));
        assertAllAccountedFor();
    }

    @Test
    void anInstanceThatWasReplacedBeforeWeNoticedIsReachedAgain() {
        FakeRfqService first = start(1, 64).getFirst();
        first.close();
        services.remove(first);
        FakeRfqService again = new FakeRfqService(9, first.at);
        services.add(again);
        await(() -> counters.reopened.get() > 0 && client.connectedInstances() == 1 && again.hasSessions(1));
        long ticket = ask(1, 1);
        await(() -> heard.containsKey(ticket));
        assertEquals(9, heard.get(ticket).instanceId);
    }

    @Test
    void theClientMayBeThereFirst() {
        AeronRfqClient.Instance at;
        try (FakeRfqService neverUsed = new FakeRfqService(1)) {
            at = neverUsed.at;
        }
        client = new AeronRfqClient(aeron, List.of(at), () -> now, new SplittableRandom(1), TIMEOUT, 64, counters,
                new Recorder());
        turnAll();
        assertEquals(RfqClient.NOT_SENT, ask(1, 1));
        FakeRfqService service = new FakeRfqService(1, at);
        services.add(service);
        await(() -> client.connectedInstances() == 1 && service.hasSessions(1));
        long ticket = ask(1, 1);
        await(() -> heard.containsKey(ticket));
        assertEquals(0, counters.reopened.get());
    }

    @Test
    void aPauseOfOurOwnThreadIsNoTimeout() throws InterruptedException {
        FakeRfqService service = start(1, 64).getFirst();
        ask(1, 1);
        // The answer gets here while we do not look.
        while (service.requestCount == 0) {
            service.serve();
            Thread.onSpinWait();
        }
        Thread.sleep(50);
        now += 10 * TIMEOUT;
        client.doWork();
        await(() -> heard.size() == 1);
        assertEquals(RfqStatus.QUOTED, heard.values().iterator().next().status);
        assertEquals(0, counters.timeouts.get());
    }

    @Test
    void afterAPauseEvenMoreAnswersThanOnePollReadsAreNotLate() throws InterruptedException {
        FakeRfqService service = start(1, 1_024).getFirst();
        for (int i = 0; i < 500; i++) {
            ask(1, 1);
        }
        while (service.requestCount < 500) {
            service.serve();
            Thread.onSpinWait();
        }
        Thread.sleep(100);
        now += 10 * TIMEOUT;
        client.doWork();
        assertEquals(0, counters.timeouts.get(), counters.toString());
        assertEquals(500, heard.size(), "all in one turn");
        assertTrue(heard.values().stream().allMatch(answer -> answer.status == RfqStatus.QUOTED));
    }

    @Test
    void aNewTermOfTheLogDelaysNothing() {
        FakeRfqService service = start(1, 1_024).getFirst();
        // More than two terms of 1 MB, a few at a time, so the window never closes.
        for (int round = 1; round <= 250; round++) {
            for (int i = 0; i < 100; i++) {
                ask(1, 1);
            }
            int all = round * 100;
            await(() -> heard.size() == all);
        }
        assertEquals(25_000, service.requestCount);
        assertEquals(0, counters.backPressured.get(), "ADMIN_ACTION is tried again at once");
    }

    @Test
    void itStartsWithAnyOfThem() {
        start(2, 64);
        Set<Integer> first = new HashSet<>();
        SplittableRandom random = new SplittableRandom(3);
        List<AeronRfqClient.Instance> instances = services.stream().map(service -> service.at).toList();
        for (int i = 0; i < 20; i++) {
            try (AeronRfqClient one = new AeronRfqClient(aeron, instances, () -> now, random, TIMEOUT, 1, counters,
                    new Recorder())) {
                first.add(one.currentInstance());
            }
        }
        assertEquals(Set.of(0, 1), first);
    }

    @Test
    void onceWarmItAllocatesNothing() throws InterruptedException {
        List<FakeRfqService> both = new ArrayList<>(List.of(new FakeRfqService(1), new FakeRfqService(2)));
        services.addAll(both);
        // Every other request is asked twice.
        both.forEach(service -> service.behaviour = (asked, session) -> session.send(
                asked.amount == 1 ? service.answer(asked, RfqStatus.NOT_READY) : service.quoted(asked)));
        long[] count = new long[1];
        client = new AeronRfqClient(aeron, both.stream().map(service -> service.at).toList(), System::nanoTime,
                new SplittableRandom(1), TimeUnit.SECONDS.toNanos(20), 64, counters, new RfqClient.Listener() {
                    @Override
                    public void onAnswer(long ticket, RfqAnswer answer, long received, long roundTrip, int attempts) {
                        count[0]++;
                    }

                    @Override
                    public void onNoAnswer(long ticket, int attempts) {
                        count[0]++;
                    }
                });
        Thread serving = new Thread(() -> {
            while (!Thread.currentThread().isInterrupted()) {
                both.forEach(FakeRfqService::serve);
                Thread.yield();
            }
        });
        serving.start();
        try {
            while (client.connectedInstances() < 2) {
                client.doWork();
                Thread.sleep(1);
            }
            request.clientId = 1;
            request.side = Side.BUY.id;
            long allocated = Allocations.onceWarm(() -> {
                for (int i = 0; i < 5_000; i++) {
                    long before = count[0];
                    request.amount = 1 + i % 2;
                    client.ask(request);
                    while (count[0] == before) {
                        client.doWork();
                        Thread.onSpinWait();
                    }
                }
            });
            assertTrue(allocated < 5_000, allocated + " bytes for 5,000 requests");
            assertEquals(5_000, counters.secondAttempts.get());
        } finally {
            serving.interrupt();
            serving.join();
        }
    }

    private List<FakeRfqService> start(int instances, int maxInFlight) {
        return startWith(() -> now, instances, maxInFlight);
    }

    private List<FakeRfqService> startWith(NanoClock clock, int instances, int maxInFlight) {
        for (int i = 1; i <= instances; i++) {
            services.add(new FakeRfqService(i));
        }
        client = new AeronRfqClient(aeron, services.stream().map(service -> service.at).toList(), clock,
                new SplittableRandom(7), TIMEOUT, maxInFlight, counters, new Recorder());
        await(() -> client.connectedInstances() == instances
                && services.stream().allMatch(service -> service.hasSessions(1)));
        return List.copyOf(services);
    }

    private long ask(int clientId, long amount) {
        request.clientId = clientId;
        request.pairId = 1;
        request.side = Side.BUY.id;
        request.amount = amount;
        request.maxResults = 1;
        return client.ask(request);
    }

    private void turnAll() {
        services.forEach(FakeRfqService::serve);
        client.doWork();
    }

    private void await(BooleanSupplier condition) {
        while (!condition.getAsBoolean()) {
            turnAll();
            if (Thread.interrupted()) {
                throw new AssertionError("waited in vain. Heard " + heard.size() + ", connected "
                        + client.connectedInstances() + ", " + counters);
            }
            Thread.onSpinWait();
        }
    }

    private void assertAllAccountedFor() {
        assertEquals(counters.asked.get(), counters.answered.get() + counters.unanswered.get());
        assertEquals(counters.asked.get(), heard.size());
    }

    private final class Recorder implements RfqClient.Listener {
        @Override
        public void onAnswer(long ticket, RfqAnswer answer, long receivedNanos, long roundTripNanos, int attempts) {
            hear(ticket, new Heard(RfqStatus.of(answer.status), answer.clientId,
                    answer.matchCount == 0 ? 0 : answer.volumes[0], answer.instanceId, roundTripNanos, attempts));
        }

        @Override
        public void onNoAnswer(long ticket, int attempts) {
            hear(ticket, new Heard(null, 0, 0, 0, 0, attempts));
        }

        private void hear(long ticket, Heard what) {
            heardAt.put(ticket, System.nanoTime());
            if (heard.put(ticket, what) != null) {
                throw new AssertionError("heard twice of " + ticket);
            }
        }
    }
}
