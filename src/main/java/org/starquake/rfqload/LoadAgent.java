package org.starquake.rfqload;

import io.aeron.Aeron;
import org.HdrHistogram.SingleWriterRecorder;
import org.agrona.collections.Long2ObjectHashMap;
import org.agrona.concurrent.NanoClock;
import org.starquake.refdata.CurrencyCode;
import org.starquake.refdata.PairRegistry;
import org.starquake.rfq.AeronRfqClient;
import org.starquake.rfq.PriceJourney;
import org.starquake.rfq.RfqAnswer;
import org.starquake.rfq.RfqClient;
import org.starquake.rfq.RfqClientCounters;
import org.starquake.rfq.RfqRequest;
import org.starquake.rfq.RfqStatus;

import java.math.BigInteger;
import java.util.ArrayDeque;
import java.util.List;
import java.util.SplittableRandom;

/**
 * Sends requests on a timetable over many connections, and keeps account of each. One thread does all of it.
 *
 * <p>A request goes out when it is due, whether or not earlier ones have been answered, and its time runs from when it
 * was due. If the service stalls, all that were due in the meantime have waited, and that shows. The same if we stall
 * ourselves. A client that sends the next request only after the answer would hide both.
 *
 * <p>It checks the {@link RfqClient} too: it has its own record of what was asked, and compares each answer with it.
 */
final class LoadAgent {
    /** Read answers at least this often, also when far behind with sending. */
    private static final int MAX_SENT_PER_TURN = 32;

    private final NanoClock clock;
    private final Timetable timetable;
    private final RequestMix mix;
    private final int heavyClient;
    private final AnswerChecker checker;
    private final Connection[] connections;
    private final RfqClientCounters counters;
    /** For a line each second, read by another thread. */
    final SingleWriterRecorder recentRoundTrips = new SingleWriterRecorder(Times.HIGHEST_NANOS, 2);

    private final RfqRequest request = new RfqRequest();
    private final PriceJourney journey = new PriceJourney();
    private final ArrayDeque<Pending> free = new ArrayDeque<>();
    private long inFlight;
    private PhaseResult result;

    /** @param checker or null */
    LoadAgent(Aeron aeron, List<AeronRfqClient.Instance> instances, LoadOptions options, NanoClock clock,
              RfqClientCounters counters, AnswerChecker checker) {
        SplittableRandom random = new SplittableRandom(options.seed());
        this.clock = clock;
        this.counters = counters;
        this.checker = checker;
        heavyClient = options.heavyClient();
        timetable = new Timetable(random.split());
        mix = new RequestMix(random.split(), options.clients(), heavyClient);
        connections = new Connection[options.connections()];
        for (int i = 0; i < connections.length; i++) {
            connections[i] = new Connection(aeron, instances, options, random.split());
        }
    }

    /** Starts on the timetable. Then call {@link #doWork} until {@link #isDone}. */
    void start(PhaseResult newResult) {
        result = newResult;
        if (checker != null) {
            checker.countIn(result.checks);
        }
        mix.start(result.phase);
        result.startNanos = clock.nanoTime();
        result.lastSentNanos = result.startNanos;
        countBefore(result);
        timetable.start(result.startNanos, result.phase.requests(), result.phase.durationNanos());
    }

    /** @return 0 if there was nothing to do */
    int doWork() {
        int work = 0;
        while (work < MAX_SENT_PER_TURN && timetable.hasNext()) {
            long now = clock.nanoTime();
            if (now - timetable.nextDue() < 0) {
                break;
            }
            send(timetable.nextDue(), now);
            timetable.take();
            work++;
        }
        for (Connection connection : connections) {
            work += connection.client.doWork();
        }
        if (checker != null) {
            work += checker.doWork(clock.nanoTime());
        }
        return work;
    }

    /** Whether everything was sent, and heard about, and checked. */
    boolean isDone() {
        return !timetable.hasNext() && inFlight == 0 && (checker == null || !checker.hasWaiting());
    }

    boolean hasAllSent() {
        return !timetable.hasNext();
    }

    /** Time until the next request is due, or {@code otherwise} if there is none. */
    long untilNextDue(long otherwise) {
        return timetable.hasNext() ? timetable.nextDue() - clock.nanoTime() : otherwise;
    }

    boolean isWaitingForAnswers() {
        return inFlight > 0;
    }

    /** After {@link #isDone}, or when there is no more to wait for. */
    void finish() {
        result.lost = inFlight;
        result.timeouts += counters.timeouts.getWeak();
        result.disconnected += counters.disconnected.getWeak();
        result.secondAttempts += counters.secondAttempts.getWeak();
        result.moves += counters.moves.getWeak();
        result.backPressured += counters.backPressured.getWeak();
        result.late += counters.late.getWeak();
        result.malformed += counters.malformed.getWeak();
        result.unmatched += counters.duplicate.getWeak();
        result.wrong += counters.wrong.getWeak();
    }

    private void countBefore(PhaseResult result) {
        result.timeouts -= counters.timeouts.getWeak();
        result.disconnected -= counters.disconnected.getWeak();
        result.secondAttempts -= counters.secondAttempts.getWeak();
        result.moves -= counters.moves.getWeak();
        result.backPressured -= counters.backPressured.getWeak();
        result.late -= counters.late.getWeak();
        result.malformed -= counters.malformed.getWeak();
        result.unmatched -= counters.duplicate.getWeak();
        result.wrong -= counters.wrong.getWeak();
    }

    /** Whether every connection has every instance. */
    boolean isConnected(int instances) {
        for (Connection connection : connections) {
            if (connection.client.connectedInstances() < instances) {
                return false;
            }
        }
        return true;
    }

    private void send(long due, long now) {
        mix.next(request);
        result.due++;
        result.lateness.record(now - due);
        result.lastSentNanos = now;
        // A client always comes through the same gateway.
        Connection connection = connections[request.clientId % connections.length];
        long ticket = connection.client.ask(request);
        if (ticket == RfqClient.NOT_SENT) {
            result.notSent++;
            return;
        }
        result.sent++;
        if (result.phase.focus() == Phase.Focus.ONE_CLIENT && request.clientId == heavyClient) {
            result.heavySent++;
        }
        Pending pending = free.poll();
        if (pending == null) {
            pending = new Pending();
        }
        pending.dueNanos = due;
        pending.request.copyFrom(request);
        connection.pending.put(ticket, pending);
        inFlight++;
    }

    /** Whether the answer is about what was asked, as far as that can be seen from the two alone. */
    static boolean fits(RfqRequest asked, RfqAnswer answer) {
        if (answer.clientId != asked.clientId || answer.matchCount > asked.maxResults
                || answer.matchCount > 0 != (answer.status == RfqStatus.QUOTED.id)) {
            return false;
        }
        for (int i = 0; i < answer.matchCount; i++) {
            int pairId = answer.pairIds[i];
            if (pairId < 1 || pairId > PairRegistry.DEFAULT.maxPairId()
                    || asked.pairId != RfqRequest.ANY_PAIR && pairId != asked.pairId
                    || asked.baseCurrency != CurrencyCode.NONE
                    && PairRegistry.DEFAULT.baseCurrency(pairId) != asked.baseCurrency
                    || answer.volumes[i] < asked.amount
                    || asked.maxQuoteAgeMillis != 0
                    && answer.startTimeNanos - answer.storeTimeNanos[i] > asked.maxQuoteAgeMillis * 1_000_000L
                    || isTooWide(answer.bids[i], answer.asks[i], asked.maxSpreadMilliBps)) {
                return false;
            }
        }
        return true;
    }

    /** Thousandths of a basis point of the mid, exactly. Allocates, but only for the few that set a limit. */
    private static boolean isTooWide(long bid, long ask, int maxSpreadMilliBps) {
        if (maxSpreadMilliBps == 0) {
            return false;
        }
        BigInteger twiceMid = BigInteger.valueOf(bid).add(BigInteger.valueOf(ask));
        BigInteger spread = BigInteger.valueOf(ask).subtract(BigInteger.valueOf(bid));
        return spread.multiply(BigInteger.valueOf(20_000_000))
                .compareTo(twiceMid.multiply(BigInteger.valueOf(maxSpreadMilliBps))) > 0;
    }

    /** What we know of a request that is under way. */
    private static final class Pending {
        private final RfqRequest request = new RfqRequest();
        private long dueNanos;
    }

    /** One session, as a gateway would have, for many clients. */
    private final class Connection implements RfqClient.Listener {
        private final Long2ObjectHashMap<Pending> pending = new Long2ObjectHashMap<>();
        private final AeronRfqClient client;

        private Connection(Aeron aeron, List<AeronRfqClient.Instance> instances, LoadOptions options,
                           SplittableRandom random) {
            client = new AeronRfqClient(aeron, instances, clock, random, options.timeoutNanos(), options.maxInFlight(),
                    counters, this);
        }

        @Override
        public void onAnswer(long ticket, RfqAnswer answer, long receivedNanos, long roundTripNanos, int attempts) {
            Pending asked = pending.remove(ticket);
            if (asked == null) {
                result.unmatched++;
                return;
            }
            inFlight--;
            long fromDue = receivedNanos - asked.dueNanos;
            result.answers[answer.status]++;
            result.fromTimetable.record(fromDue);
            recentRoundTrips.recordValue(Math.clamp(fromDue, 0, Times.HIGHEST_NANOS));
            result.fromSend.record(roundTripNanos);
            if (!fits(asked.request, answer)) {
                result.wrong++;
            } else if (answer.status == RfqStatus.QUOTED.id) {
                if (journey.of(answer, 0, receivedNanos)) {
                    result.journeys[tierOf(answer.clientId)].record(journey);
                }
                if (checker != null) {
                    checker.onAnswer(asked.request, answer, receivedNanos);
                }
            } else if (answer.status == RfqStatus.BUSY.id && result.phase.focus() == Phase.Focus.ONE_CLIENT
                    && answer.clientId == heavyClient) {
                result.heavyBusy++;
            }
            free.push(asked);
        }

        @Override
        public void onNoAnswer(long ticket, int attempts) {
            Pending asked = pending.remove(ticket);
            if (asked == null) {
                result.unmatched++;
                return;
            }
            inFlight--;
            result.unanswered++;
            free.push(asked);
        }

        /**
         * The first four clients are one of each tier, in order. The others' is known only from the control service.
         */
        private int tierOf(int clientId) {
            if (clientId <= RequestMix.ACTIVE_CLIENTS) {
                return clientId;
            }
            return checker == null ? 0 : checker.tierOf(clientId);
        }
    }
}
