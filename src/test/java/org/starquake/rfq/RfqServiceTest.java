package org.starquake.rfq;

import io.aeron.ExclusivePublication;
import io.aeron.Subscription;
import io.aeron.logbuffer.FragmentHandler;
import org.agrona.concurrent.UnsafeBuffer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.starquake.Allocations;
import org.starquake.codec.ClientQuote;
import org.starquake.config.ClientListState;
import org.starquake.config.ClientListStateCodec;
import org.starquake.config.ClientRecord;
import org.starquake.config.ClientRecordCodec;
import org.starquake.observe.RfqObserver;
import org.starquake.refdata.CurrencyCode;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.stream.IntStream;
import java.util.stream.LongStream;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.starquake.rfq.Boards.EURUSD;
import static org.starquake.rfq.Boards.GOLD;
import static org.starquake.rfq.Boards.USDJPY;

/** The service over real Aeron, with its threads' steps taken by the test, so that every bound and order can be seen. */
@Timeout(30)
class RfqServiceTest {
    private static final long SECOND = TimeUnit.SECONDS.toNanos(1);
    private static final long BID = 110_000_000;
    private static final long ASK = 110_010_000;

    private RfqRig rig = new RfqRig();

    @AfterEach
    void stop() throws Exception {
        rig.close();
    }

    private void restart(RfqRig other) throws Exception {
        rig.close();
        rig = other;
    }

    // --- Answers

    @Test
    void everyRequestOfEverySessionGetsItsOwnAnswer() {
        price();
        rig.controlWith(client(7, 10_000));
        List<RfqRig.Session> sessions = List.of(rig.session(), rig.session(), rig.session());
        for (long id = 1; id <= 300; id++) {
            for (int i = 0; i < sessions.size(); i++) {
                RfqRequest request = eurusd();
                // The same ids in every session. The amount tells whose it was.
                request.requestId = id;
                request.maxResults = 1 + i;
                request.clientId = 7 + i;
                sessions.get(i).send(request);
            }
        }
        rig.await(() -> sessions.stream().allMatch(session -> session.received.size() >= 300));
        IntStream.range(0, 50).forEach(i -> rig.turn());

        for (int i = 0; i < sessions.size(); i++) {
            List<RfqAnswer> received = sessions.get(i).received;
            assertEquals(LongStream.rangeClosed(1, 300).boxed().toList(), received.stream().map(a -> a.requestId).toList());
            int clientId = 7 + i;
            assertTrue(received.stream().allMatch(a -> a.clientId == clientId && a.instanceId == RfqRig.INSTANCE));
        }
        rig.assertAllAccountedFor(900);
        assertEquals(300, rig.counters.answered(RfqStatus.QUOTED).get());
        assertEquals(600, rig.counters.answered(RfqStatus.UNKNOWN_CLIENT).get());
    }

    @Test
    void anAnswerHasThePriceWithTheOverlayAndTheTimes() {
        ClientQuote quote = quote(EURUSD, BID, ASK);
        quote.newestSourceTimeNanos = 11;
        quote.newestReceiveTimeNanos = 12;
        quote.heldNanos = 13;
        quote.configRevision = 14;
        RfqRig.Engine engine = engineThatSent(quote);
        long stored = rig.now;
        ClientRecord client = client(7, 100);
        client.revision = 55;
        client.general.markupTicks = 2;
        rig.controlWith(client);
        RfqRig.Session session = rig.session();
        rig.now += 1_000_000;

        RfqAnswer answer = session.ask(eurusd());

        assertEquals(RfqStatus.QUOTED.id, answer.status);
        assertEquals(1, answer.matchCount);
        assertEquals(EURUSD, answer.pairIds[0]);
        assertEquals(BID - 2_000, answer.bids[0]);
        assertEquals(ASK + 2_000, answer.asks[0]);
        assertEquals(55, answer.clientRevision);
        assertEquals(1, answer.quoteSequences[0]);
        assertEquals(14, answer.configRevisions[0]);
        assertArrayEquals(new long[]{11, 12, stored, stored, 13}, new long[]{answer.newestSourceTimeNanos[0],
                answer.newestReceiveTimeNanos[0], answer.quoteSendTimeNanos[0], answer.storeTimeNanos[0], answer.heldNanos[0]});
        assertEquals(rig.now, answer.startTimeNanos);
        assertEquals(rig.now, answer.sendTimeNanos);
        engine.close();
    }

    @Test
    void timesOfOtherMachinesAreSentAsUnknownAndNotObserved() throws Exception {
        List<String> observed = new ArrayList<>();
        restart(new RfqRig(false, recordInto(observed)));
        price();
        rig.controlWith(client(7, 100));
        long stored = rig.now;
        rig.now += 500;

        RfqAnswer answer = rig.session().ask(eurusd());

        assertEquals(RfqAnswer.UNKNOWN_TIME, answer.newestSourceTimeNanos[0]);
        assertEquals(RfqAnswer.UNKNOWN_TIME, answer.newestReceiveTimeNanos[0]);
        assertEquals(RfqAnswer.UNKNOWN_TIME, answer.quoteSendTimeNanos[0]);
        assertEquals(stored, answer.storeTimeNanos[0]);
        assertEquals(List.of("answer " + stored + " " + rig.now + " " + rig.now), observed);
    }

    @Test
    void theObserverHearsOfPricesAndAnswers() throws Exception {
        List<String> observed = new ArrayList<>();
        restart(new RfqRig(true, recordInto(observed)));
        price();
        rig.controlWith(client(7, 100));
        RfqRig.Session session = rig.session();
        session.ask(eurusd());
        session.ask(Boards.request(USDJPY, 1_000_000));

        assertEquals(List.of("price " + rig.now + " " + rig.now, "answer " + rig.now + " " + rig.now + " " + rig.now,
                "answer " + RfqObserver.NO_PRICE + " " + rig.now + " " + rig.now), observed);
    }

    @Test
    void theShelfTimeIsThatOfTheBestMatch() throws Exception {
        List<String> observed = new ArrayList<>();
        restart(new RfqRig(true, recordInto(observed)));
        RfqRig.Engine engine = price();
        long best = rig.now;
        rig.now += 1_000;
        engine.send(quote(Boards.pairId("GBPUSD"), BID, ASK + 50_000));
        awaitKept(2);
        rig.controlWith(client(7, 100));
        rig.now += 1_000;
        observed.clear();

        assertEquals(2, rig.session().ask(Boards.request(RfqRequest.ANY_PAIR, 1_000_000)).matchCount);
        assertEquals(List.of("answer " + best + " " + rig.now + " " + rig.now), observed);
    }

    // --- Every status, and which comes first

    @Test
    void theFirstStatusThatAppliesIsTheAnswer() {
        RfqRig.Session session = rig.session();
        RfqRequest bad = eurusd();
        bad.side = 0;
        assertEquals(RfqStatus.NOT_READY, session.statusOf(bad), "before anything else");

        price();
        rig.controlWith(client(7, 1));
        bad.clientId = 99;
        RfqAnswer answer = session.ask(bad);
        assertEquals(RfqStatus.BAD_REQUEST.id, answer.status);
        assertEquals(RfqReason.SIDE.id, answer.reason);
        RfqRequest unknown = eurusd();
        unknown.clientId = 99;
        answer = session.ask(unknown);
        assertEquals(RfqStatus.UNKNOWN_CLIENT.id, answer.status);
        assertEquals(RfqReason.NONE.id, answer.reason);
        unknown.clientId = -1;
        assertEquals(RfqStatus.UNKNOWN_CLIENT, session.statusOf(unknown));

        assertEquals(RfqStatus.QUOTED, session.statusOf(eurusd()), "the others took nothing from the allowance");
        answer = session.ask(Boards.request(USDJPY, 1_000_000));
        assertEquals(RfqStatus.BUSY.id, answer.status, "before the board is asked");
        assertEquals(0, answer.matchCount);
        assertEquals(1, answer.clientRevision);
        rig.now += SECOND;
        assertEquals(RfqStatus.NO_PRICE, session.statusOf(Boards.request(USDJPY, 1_000_000)));
        rig.now += SECOND;
        answer = session.ask(Boards.request(EURUSD, 900_000_000));
        assertEquals(RfqStatus.NO_MATCH.id, answer.status);
        assertEquals(RfqReason.AMOUNT.id, answer.reason);
        rig.assertAllAccountedFor(8);
        for (RfqStatus status : RfqStatus.values()) {
            assertTrue(rig.counters.answered(status).get() > 0, status.toString());
        }
    }

    @Test
    void whatCannotBeReadIsCountedAndHasNoAnswer() {
        price();
        rig.controlWith(client(7, 100));
        RfqRig.Session session = rig.session();
        RfqRig.offer(session.requests, new UnsafeBuffer(new byte[40]), 40);
        RfqRig.offer(session.requests, new UnsafeBuffer(new byte[3]), 3);

        assertEquals(RfqStatus.QUOTED, session.statusOf(eurusd()));
        assertEquals(1, session.received.size());
        assertEquals(2, rig.counters.requestsUnreadable.get());
        rig.assertAllAccountedFor(3);
    }

    @Test
    void theAllowanceIsTheClientsOverAllItsSessionsAndFillsEvenly() {
        price();
        RfqRig.Control control = rig.controlWith(client(7, 10), client(8, 10));
        RfqRig.Session one = rig.session();
        RfqRig.Session two = rig.session();
        assertEquals(10, quotedOf(7, 8, one, two));
        assertEquals(10, quotedOf(8, 16, one), "another client has its own");

        rig.now += SECOND / 10 - 1;
        assertEquals(0, quotedOf(7, 1, one));
        rig.now += 1;
        assertEquals(1, quotedOf(7, 2, one, two));
        rig.now += 60 * SECOND;
        price();
        assertEquals(10, quotedOf(7, 20, two), "never more than a second's worth");

        // A change gives nothing extra, and the new rate counts from then on.
        ClientRecord changed = client(7, 1_000);
        changed.revision = 2;
        control.send(changed);
        rig.await(() -> rig.service.clientCounters().forwarded.get() == 3);
        rig.turn();
        assertEquals(0, quotedOf(7, 1, two));
        rig.now += SECOND / 100;
        assertEquals(10, quotedOf(7, 20, two));
        assertEquals(rig.counters.answered(RfqStatus.BUSY).get(), rig.counters.busyOverRate.get());
    }

    @Test
    void whatHasWaitedTooLongIsBusyAndTakesNothingFromTheAllowance() {
        RfqRig.Engine engine = price();
        // Just enough for those that get a price. If the others took any, the last ones would get none.
        rig.controlWith(client(7, 2 * RequestServer.SESSION_LIMIT + 10));
        RfqRig.Session session = rig.session();
        for (int i = 0; i < 100; i++) {
            session.send(eurusd());
        }
        awaitArrival(session);
        rig.turn();
        assertEquals(RequestServer.SESSION_LIMIT, rig.counters.requestsReceived.get());
        rig.now += RequestServer.MAX_WAIT_NANOS;
        rig.turn();
        assertEquals(0, rig.counters.busyWaiting.get(), "exactly the limit passes");

        rig.now += 1;
        // These came later, so nobody can say that they have waited.
        for (int i = 0; i < 10; i++) {
            session.send(eurusd());
        }
        rig.await(() -> session.received.size() == 110);
        assertEquals(100 - 2 * RequestServer.SESSION_LIMIT, rig.counters.busyWaiting.get());
        assertEquals(RfqStatus.QUOTED.id, session.received.getLast().status);
        assertEquals(0, rig.counters.busyOverRate.get());
        rig.assertAllAccountedFor(110);
        engine.close();
    }

    @Test
    void otherStatusesComeBeforeBusyAlsoForWhatHasWaitedTooLong() {
        RfqRig.Session session = rig.session();
        sendAndLetTheLastOnesWait(session, eurusd());
        assertEquals(RfqStatus.NOT_READY.id, session.received.getLast().status);
        assertEquals(0, rig.counters.busyWaiting.get());

        price();
        rig.controlWith(client(7, 1_000));
        RfqRequest bad = eurusd();
        bad.side = 0;
        sendAndLetTheLastOnesWait(session, bad);
        assertEquals(RfqStatus.BAD_REQUEST.id, session.received.getLast().status);
        RfqRequest unknown = eurusd();
        unknown.clientId = 99;
        sendAndLetTheLastOnesWait(session, unknown);
        assertEquals(RfqStatus.UNKNOWN_CLIENT.id, session.received.getLast().status);
        assertEquals(0, rig.counters.busyWaiting.get());
        sendAndLetTheLastOnesWait(session, eurusd());
        assertEquals(RfqStatus.BUSY.id, session.received.getLast().status, "they did wait too long");
    }

    /** More than one turn reads, and the clock moves on before the next turn. */
    private void sendAndLetTheLastOnesWait(RfqRig.Session session, RfqRequest request) {
        int expected = session.received.size() + 2 * RequestServer.SESSION_LIMIT;
        for (int i = 0; i < 2 * RequestServer.SESSION_LIMIT; i++) {
            session.send(request);
        }
        awaitArrival(session);
        rig.turn();
        rig.now += RequestServer.MAX_WAIT_NANOS + 1;
        rig.await(() -> session.received.size() == expected);
    }

    @Test
    void aRaisedRateDoesNotCountForTheTimeBeforeIt() {
        price();
        RfqRig.Control control = rig.controlWith(client(7, 10));
        RfqRig.Session session = rig.session();
        assertEquals(10, quotedOf(7, 11, session));
        rig.now += 9 * SECOND / 10;
        ClientRecord raised = client(7, 1_000);
        raised.revision = 2;
        control.send(raised);
        rig.await(() -> rig.service.clientCounters().forwarded.get() == 2);
        rig.turn();
        assertEquals(9, quotedOf(7, 20, session));
    }

    // --- Sessions

    @Test
    void requestsThatComeBeforeTheirAnswerStreamIsOpenAreAnswered() {
        price();
        rig.controlWith(client(7, 1_000));
        RfqRig.Session session = rig.newSession();
        // The service has not had a turn since, so it has not even asked for a stream to answer on.
        for (int i = 1; i <= 100; i++) {
            RfqRequest request = eurusd();
            request.requestId = i;
            session.send(request);
        }
        assertEquals(0, rig.counters.requestsReceived.get());
        rig.await(() -> session.received.size() == 100);
        assertEquals(0, rig.counters.answersDropped.get());
        assertEquals(1, session.received.getFirst().requestId);
    }

    /** As many as its stream of requests holds. A gateway does that after a pause, and may then pause again. */
    @Test
    void noAnswerToFiveThousandRequestsAtOnceIsDroppedThoughNobodyReadsThemYet() {
        RfqRig.Engine engine = price();
        for (String symbol : List.of("EURGBP", "EURJPY")) {
            engine.send(quote(Boards.pairId(symbol), BID, ASK));
        }
        awaitKept(3);
        rig.controlWith(client(7, ClientRecord.MAX_REQUESTS_PER_SECOND));
        RfqRig.Session session = rig.session();
        session.stopped = true;
        RfqRequest request = Boards.request(RfqRequest.ANY_PAIR, 1_000_000);
        request.baseCurrency = CurrencyCode.of("EUR");
        for (int i = 0; i < 5_000; i++) {
            session.send(request);
            rig.turn();
        }
        rig.await(() -> rig.counters.requestsReceived.get() == 5_000);
        assertEquals(0, rig.counters.answersDropped.get());

        session.stopped = false;
        rig.await(() -> session.received.size() == 5_000);
        assertTrue(session.received.stream().allMatch(answer -> answer.matchCount == 3));
    }

    @Test
    void aSessionThatStopsReadingLosesItsOwnAnswersAndDelaysNobody() {
        price();
        rig.controlWith(client(7, 10_000));
        RfqRig.Session stuck = rig.session();
        RfqRig.Session good = rig.session();
        stuck.stopped = true;
        long sent = 0;
        while (rig.counters.answersDropped.get() < 100) {
            stuck.send(eurusd());
            sent++;
            rig.turn();
        }
        // The stuck one still asks, and the other one is answered all the same.
        for (int i = 0; i < 200; i++) {
            stuck.send(eurusd());
            good.ask(eurusd());
            sent += 2;
        }
        assertEquals(200, good.received.size());
        long requests = sent;
        rig.await(() -> rig.counters.requestsReceived.get() == requests);
        rig.assertAllAccountedFor(requests);

        // It reads again, and is served again.
        stuck.stopped = false;
        rig.await(() -> stuck.received.size() == rig.answered() - 200);
        int before = stuck.received.size();
        stuck.ask(eurusd());
        assertEquals(before + 1, stuck.received.size());
    }

    @Test
    void aSessionsStreamIsClosedWithItAndOthersGoOn() {
        price();
        rig.controlWith(client(7, 10_000));
        RfqRig.Session first = rig.session();
        RfqRig.Session second = rig.session();
        first.ask(eurusd());
        first.close();
        rig.await(() -> rig.counters.sessionsClosed.get() == 1);
        rig.await(() -> rig.answerStreams() == 1);
        RfqRig.Session third = rig.session();
        assertEquals(RfqStatus.QUOTED, third.statusOf(eurusd()));
        assertEquals(RfqStatus.QUOTED, second.statusOf(eurusd()));
        assertEquals(3, rig.counters.sessionsOpened.get());
        assertEquals(0, rig.counters.answersDropped.get());
    }

    @Test
    void aSessionThatNamesNoAnswerStreamIsRefusedAndHarmsNobody() {
        price();
        rig.controlWith(client(7, 100));
        try (ExclusivePublication nameless = rig.aeron.addExclusivePublication(rig.requestChannel,
                RfqChannels.REQUEST_STREAM_ID)) {
            rig.await(() -> rig.counters.sessionsRefused.get() == 1);
            RfqRig.offer(nameless, new UnsafeBuffer(new byte[60]), 60);
            assertEquals(RfqStatus.QUOTED, rig.session().statusOf(eurusd()));
        }
        assertEquals(1, rig.counters.requestsReceived.get());
        assertEquals(1, rig.counters.sessionsRefused.get(), "asked for once");
    }

    // --- The engine

    @Test
    void anEngineThatFallsSilentHasNoPriceUntilItSpeaksAgain() {
        RfqRig.Engine engine = price();
        rig.controlWith(client(7, 100));
        RfqRig.Session session = rig.session();
        rig.now += QuoteMatcher.SILENT_NANOS - 1;
        assertEquals(RfqStatus.QUOTED, session.statusOf(eurusd()));
        rig.now += 1;
        assertEquals(RfqStatus.NO_PRICE, session.statusOf(eurusd()));
        engine.send(quote(EURUSD, BID, ASK));
        awaitKept(2);
        assertEquals(RfqStatus.QUOTED, session.statusOf(eurusd()));
    }

    @Test
    void anEngineThatIsGoneTakesItsPricesWithIt() {
        RfqRig.Engine engine = price();
        rig.controlWith(client(7, 100));
        RfqRig.Session session = rig.session();
        assertEquals(RfqStatus.QUOTED, session.statusOf(eurusd()));
        lose(engine);
        assertEquals(RfqStatus.NO_PRICE, session.statusOf(eurusd()));
        price();
        assertEquals(RfqStatus.QUOTED, session.statusOf(eurusd()), "from the next engine");
    }

    /** The old engine's quotes still wait when the new one's are read. They must not take the price back. */
    @Test
    void whatIsLeftOfAReplacedEngineNeverBeatsTheNewOne() {
        rig.controlWith(client(7, 10_000));
        RfqRig.Session session = rig.session();
        RfqRig.Engine old = rig.new Engine();
        int waiting = 3 * QuoteReader.FRAGMENT_LIMIT * QuoteReader.MAX_ROUNDS;
        old.send(quote(USDJPY, 15_000_000_000L, 15_001_000_000L));
        awaitKept(1);
        for (int i = 1; i < waiting; i++) {
            old.send(quote(EURUSD, BID - 1_000_000, ASK - 1_000_000));
        }
        RfqRig.Engine replacement = rig.new Engine();
        replacement.send(quote(EURUSD, BID, ASK));

        rig.await(() -> rig.counters.quotesReceived.get() == waiting + 1);
        assertTrue(rig.counters.quotesSuperseded.get() > QuoteReader.FRAGMENT_LIMIT, rig.counters.toString());
        assertEquals(BID, session.ask(eurusd()).bids[0]);
        assertEquals(RfqStatus.QUOTED, session.statusOf(yen()), "the new one has not priced this pair yet");

        lose(old);
        assertEquals(RfqStatus.NO_PRICE, session.statusOf(yen()));
        assertEquals(BID, session.ask(eurusd()).bids[0], "losing the old one leaves the new one's price");

        // And if the new one goes, another may price the pair again.
        lose(replacement);
        assertEquals(RfqStatus.NO_PRICE, session.statusOf(eurusd()));
        price();
        assertEquals(RfqStatus.QUOTED, session.statusOf(eurusd()));
    }

    @Test
    void anOlderEngineThatIsStillThereTakesOverAgain() {
        rig.controlWith(client(7, 100));
        RfqRig.Session session = rig.session();
        RfqRig.Engine older = price();
        RfqRig.Engine newer = price();
        older.send(quote(EURUSD, BID - 1_000, ASK));
        rig.await(() -> rig.counters.quotesSuperseded.get() == 1);
        lose(newer);
        older.send(quote(EURUSD, BID - 2_000, ASK));
        awaitKept(3);
        assertEquals(BID - 2_000, session.ask(eurusd()).bids[0]);
    }

    @Test
    void everyQuoteIsCountedOnceAndGapsAreNoticed() {
        RfqRig.Engine engine = price();
        engine.lose(GOLD, 5);
        engine.send(quote(EURUSD, BID, ASK));
        engine.sendOn(GOLD, Boards.quote(GOLD + 1, EURUSD, 1_000_000, BID, ASK));
        engine.sendOn(GOLD, quote(99, BID, ASK));
        engine.sendOn(GOLD, quote(-1, BID, ASK));
        RfqRig.offer(engine.stream(GOLD), new UnsafeBuffer(new byte[50]), 50);
        rig.await(() -> rig.counters.quotesReceived.get() == 6);
        assertEquals(2, rig.counters.quotesKept.get());
        assertEquals(3, rig.counters.quotesRefused.get());
        assertEquals(1, rig.counters.quotesMalformed.get());
        assertEquals(5, rig.counters.quotesMissed.get());
    }

    // --- The control service

    @Test
    void isReadyOnlyOnceTheWholeListIsHeardAndThenForGood() {
        price();
        RfqRig.Session session = rig.session();
        ClientRecord lost = client(8, 100);
        try (RfqRig.Control control = rig.new Control()) {
            control.send(client(7, 100));
            control.count(lost);
            control.sendList();
            rig.await(() -> rig.service.clientCounters().lists.get() == 1);
            assertEquals(RfqStatus.NOT_READY, session.statusOf(eurusd()), "one was lost");

            control.send(lost);
            rig.await(() -> rig.service.clientCounters().forwarded.get() == 2);
            assertEquals(RfqStatus.NOT_READY, session.statusOf(eurusd()), "it cannot know yet that this was all");
            control.sendList(RfqRig.INSTANCE);
            rig.await(() -> rig.service.clientCounters().refused.get() == 1);
            assertEquals(RfqStatus.NOT_READY, session.statusOf(eurusd()), "another instance's list says nothing");
            assertEquals(0, rig.counters.ready.get());
            control.sendList();
            rig.await(() -> rig.service.clientCounters().lists.get() == 2);
            assertEquals(RfqStatus.QUOTED, session.statusOf(eurusd()));

            control.count(client(9, 100));
            control.sendList();
            rig.await(() -> rig.service.clientCounters().lists.get() == 3);
            assertEquals(RfqStatus.QUOTED, session.statusOf(eurusd()), "once ready, always ready");
            assertEquals(1, rig.counters.ready.get());
        }
        rig.now += 3600 * SECOND;
        price();
        assertEquals(RfqStatus.QUOTED, session.statusOf(eurusd()), "the control service has gone");

        ClientRecord changed = client(7, 100);
        changed.revision = 2;
        changed.general.enabled = false;
        ClientRecord old = client(8, 100);
        rig.controlWith(old, changed);
        assertEquals(RfqStatus.NO_PRICE, session.statusOf(eurusd()), "a new one is listened to");
        assertEquals(1, rig.service.clientCounters().notNewer.get());
    }

    @Test
    void aRecordThatDidNotFitInTheRingIsTakenTheNextTime() throws Exception {
        restart(new RfqRig(true, RfqObserver.NONE, 4096));
        price();
        RfqRig.Session session = rig.session();
        RfqRig.Control control = rig.new Control();
        int rounds = 0;
        while (session.statusOf(eurusd()) == RfqStatus.NOT_READY) {
            assertTrue(rounds++ < 20, "each round must bring some");
            for (int id = 7; id < 207; id++) {
                control.send(client(id, 100));
            }
            control.sendList();
            // The reading thread runs ahead of the other one.
            long received = rounds * 201L;
            while (rig.service.clientCounters().received.get() < received) {
                rig.service.recordAgent().doWork();
            }
        }
        assertTrue(rig.service.clientCounters().ringFull.get() > 0);
        assertEquals(200, rig.service.clientCounters().forwarded.get(), "each once");
    }

    @Test
    void refusesRecordsThatAreWrongAndDoesNotRememberThem() {
        price();
        ClientRecord wrong = client(7, 100);
        wrong.revision = 2;
        wrong.general.markupTicks = 1_000;
        RfqRig.Control control = rig.new Control();
        control.send(wrong);
        RfqRig.offer(control.stream, new UnsafeBuffer(new byte[20]), 20);
        rig.await(() -> rig.service.clientCounters().received.get() == 2);
        assertEquals(1, rig.service.clientCounters().refused.get());
        assertEquals(1, rig.service.clientCounters().malformed.get());
        wrong.general.markupTicks = 1;
        rig.controlWith(wrong);
        assertEquals(RfqStatus.QUOTED, rig.session().statusOf(eurusd()));
    }

    @Test
    void saysOnceASecondWhichClientsItHas() {
        List<ClientListState> heard = new ArrayList<>();
        rig.await(() -> rig.instances.isConnected());
        rig.now += SECOND;
        rig.await(() -> pollLists(heard) > 0);
        assertEquals(RfqRig.INSTANCE, heard.getFirst().instanceId);
        assertEquals(0, heard.getFirst().clientCount);
        assertFalse(heard.getFirst().ready);
        heard.clear();

        RfqRig.Control control = rig.controlWith(client(7, 100), client(8, 100));
        rig.now += SECOND - 1;
        for (int i = 0; i < 100; i++) {
            rig.turn();
            assertEquals(0, pollLists(heard));
        }
        rig.now += 1;
        rig.await(() -> pollLists(heard) > 0);
        assertEquals(1, heard.size());
        assertEquals(2, heard.getFirst().clientCount);
        assertEquals(control.digest.value(), heard.getFirst().digest);
        assertTrue(heard.getFirst().ready);
    }

    private int pollLists(List<ClientListState> heard) {
        Subscription instances = rig.instances;
        return instances.poll((buffer, offset, length, header) -> {
            ClientListState list = new ClientListState();
            new ClientListStateCodec().decode(buffer, offset, length, list);
            heard.add(list);
        }, 10);
    }

    // --- Floods

    @Test
    void aFloodOfQuotesDoesNotHoldUpRequests() {
        RfqRig.Engine engine = price();
        rig.controlWith(client(7, 1_000));
        RfqRig.Session session = rig.session();
        int perTurn = QuoteReader.FRAGMENT_LIMIT * QuoteReader.MAX_ROUNDS;
        int flood = 20 * perTurn;
        for (int i = 0; i < flood; i++) {
            engine.send(quote(EURUSD, BID, ASK));
        }
        for (int i = 0; i < 30; i++) {
            session.send(eurusd());
        }
        awaitArrival(session);
        rig.turn();
        rig.turn();
        assertEquals(30, rig.counters.requestsReceived.get());
        assertEquals(1 + 2 * perTurn, rig.counters.quotesReceived.get(), "and the quotes still wait");
        assertEquals(2, rig.counters.quoteBoundReached.get());
    }

    @Test
    void aFloodOfRequestsDoesNotHoldUpQuotesNorOtherSessions() {
        RfqRig.Engine engine = price();
        rig.controlWith(client(7, 10_000));
        List<RfqRig.Session> sessions = IntStream.range(0, 6).mapToObj(i -> rig.session()).toList();
        for (RfqRig.Session session : sessions) {
            for (int i = 0; i < 500; i++) {
                session.send(eurusd());
            }
        }
        sessions.forEach(this::awaitArrival);
        engine.send(quote(EURUSD, BID - 1_000, ASK));
        for (int turn = 1; turn <= 3; turn++) {
            rig.turn();
            assertEquals(turn * RequestServer.TURN_LIMIT, rig.counters.requestsReceived.get());
            assertEquals(2, rig.counters.quotesKept.get(), "read before the first of the requests");
        }
        rig.await(() -> sessions.stream().allMatch(session -> session.received.size() >= 2 * RequestServer.SESSION_LIMIT));
        for (RfqRig.Session session : sessions) {
            assertEquals(BID - 1_000, session.received.getFirst().bids[0]);
        }
        // All took turns, so none is far ahead of another.
        assertTrue(rig.counters.requestsReceived.get() < 500 * 6);
    }

    @Test
    void noTwoCountersShareALabel() {
        List<String> labels = new ArrayList<>();
        rig.countersManager.forEach((id, label) -> labels.add(label));
        assertEquals(labels.size(), new HashSet<>(labels).size(), labels.toString());
    }

    // --- The steady state

    @Test
    void allocatesNothingInTheSteadyState() {
        RfqRig.Engine engine = price();
        ClientRecord client = client(7, 10_000);
        RfqRig.Control control = rig.controlWith(client);
        RfqRig.Session session = rig.session();
        ClientQuote quote = quote(EURUSD, BID, ASK);
        RfqRequest request = Boards.request(RfqRequest.ANY_PAIR, 1_000_000);
        int[] answers = new int[1];
        FragmentHandler count = (buffer, offset, length, header) -> answers[0]++;
        UnsafeBuffer message = new UnsafeBuffer(new byte[2048]);
        ClientRecordCodec recordCodec = new ClientRecordCodec();

        long allocated = Allocations.onceWarm(() -> {
            for (int i = 0; i < 20_000; i++) {
                engine.send(quote);
                client.revision++;
                RfqRig.offer(control.stream, message, recordCodec.encode(client, message, 0));
                int expected = answers[0] + 1;
                session.send(request);
                while (answers[0] < expected) {
                    rig.turn();
                    session.poll(count);
                    RfqRig.spin();
                }
                rig.now += 1_000_000;
            }
        });
        // More than fits in one term of the answer stream, so Aeron has moved to the next one on the way.
        assertEquals(40_000, rig.counters.answered(RfqStatus.QUOTED).get());
        assertEquals(0, rig.counters.answersDropped.get());
        assertTrue(rig.service.clientCounters().forwarded.get() > 39_000);
        assertTrue(allocated < 20_000, "allocated " + allocated + " bytes");
    }

    // --- Helpers

    /** An engine that has sent a price of EURUSD to Gold, which has been stored. */
    private RfqRig.Engine price() {
        return engineThatSent(quote(EURUSD, BID, ASK));
    }

    private RfqRig.Engine engineThatSent(ClientQuote quote) {
        long kept = rig.counters.quotesKept.get();
        RfqRig.Engine engine = rig.new Engine();
        engine.send(quote);
        awaitKept(kept + 1);
        return engine;
    }

    /** Closes it and waits until the service has seen that. */
    private void lose(RfqRig.Engine engine) {
        long lost = rig.counters.enginesLost.get();
        engine.close();
        rig.await(() -> rig.counters.enginesLost.get() == lost + 4);
    }

    private void awaitKept(long count) {
        rig.await(() -> rig.counters.quotesKept.get() >= count);
    }

    /** Until all that this session sent is where the service can read it, without giving the service a turn. */
    private void awaitArrival(RfqRig.Session session) {
        while (rig.arrivedPosition(session) < session.requests.position()) {
            RfqRig.spin();
        }
    }

    /** @return how many of these were answered with a price, each session asking so often in turn */
    private int quotedOf(int clientId, int times, RfqRig.Session... sessions) {
        int quoted = 0;
        for (int i = 0; i < times; i++) {
            for (RfqRig.Session session : sessions) {
                RfqRequest request = eurusd();
                request.clientId = clientId;
                RfqStatus status = session.statusOf(request);
                assertTrue(status == RfqStatus.QUOTED || status == RfqStatus.BUSY, status.toString());
                quoted += status == RfqStatus.QUOTED ? 1 : 0;
            }
        }
        return quoted;
    }

    private static RfqObserver recordInto(List<String> observed) {
        return new RfqObserver() {
            @Override
            public void onPriceStored(long engineSent, long stored) {
                observed.add("price " + engineSent + " " + stored);
            }

            @Override
            public void onAnswerSent(long stored, long started, long sent) {
                observed.add("answer " + stored + " " + started + " " + sent);
            }
        };
    }

    private static ClientQuote quote(int pairId, long bid, long ask) {
        return Boards.quote(GOLD, pairId, 1_000_000, bid, ask);
    }

    private static RfqRequest eurusd() {
        return Boards.request(EURUSD, 1_000_000);
    }

    private static RfqRequest yen() {
        return Boards.request(USDJPY, 1_000_000);
    }

    private static ClientRecord client(int id, int rate) {
        ClientRecord client = Boards.client(GOLD);
        client.clientId = id;
        client.maxRequestsPerSecond = rate;
        return client;
    }
}
