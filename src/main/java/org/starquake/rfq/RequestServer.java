package org.starquake.rfq;

import io.aeron.Aeron;
import io.aeron.Image;
import io.aeron.logbuffer.BufferClaim;
import io.aeron.logbuffer.FragmentHandler;
import io.aeron.logbuffer.Header;
import org.agrona.DirectBuffer;
import org.agrona.concurrent.NanoClock;
import org.starquake.codec.DecodeResult;
import org.starquake.observe.RfqObserver;
import org.starquake.refdata.PairRegistry;

import java.util.ArrayList;
import java.util.List;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.TimeUnit;

/**
 * Reads requests and answers them: one answer for each request that can be read, on the stream of the session it came
 * from. All but {@link #onImage} is for the service thread.
 *
 * <p>The first status that applies is the answer:
 * <ol>
 * <li>{@code NOT_READY}, because nothing else we could say about a client is certain yet, and another instance may know
 * <li>{@code BAD_REQUEST}, which is so whoever asks
 * <li>{@code UNKNOWN_CLIENT}
 * <li>{@code BUSY}: too much is waiting, and then nothing is taken from the client's allowance, or the allowance is used up
 * <li>what the board says
 * </ol>
 */
final class RequestServer {
    /** Per session and turn, so that one that asks a lot does not hold up the others. */
    static final int SESSION_LIMIT = 16;
    /** For all sessions in a turn, so that requests without end do not hold up the quotes. Under 100 us of work. */
    static final int TURN_LIMIT = 64;
    /**
     * A request that is known to have waited this long gets {@code BUSY}, which costs us less than a price. The client
     * gives up after 250 ms. By what we can see it may have waited twice as long, so any later would be for nobody.
     */
    static final long MAX_WAIT_NANOS = TimeUnit.MILLISECONDS.toNanos(100);

    private final Aeron aeron;
    private final String answerChannel;
    private final boolean clocksCompare;
    private final PairRegistry pairs;
    private final PriceBoard board;
    private final ClientBook clients;
    private final NanoClock clock;
    private final RfqObserver observer;
    private final RfqCounters counters;

    private final Queue<Image> arrived = new ConcurrentLinkedQueue<>();
    private final List<RfqSession> sessions = new ArrayList<>();
    private final FragmentHandler onRequest = this::onRequest;
    private final RfqRequestCodec requestCodec = new RfqRequestCodec();
    private final RfqRequest request = new RfqRequest();
    private final RfqAnswerCodec answerCodec = new RfqAnswerCodec();
    private final RfqAnswer answer = new RfqAnswer();
    private final BufferClaim claim = new BufferClaim();
    /** Whose requests are being read. */
    private RfqSession current;
    /** Whose turn it is. */
    private int next;

    RequestServer(Aeron aeron, RfqServiceArgs args, PairRegistry pairs, PriceBoard board, ClientBook clients,
                  NanoClock clock, RfqObserver observer, RfqCounters counters) {
        this.aeron = aeron;
        this.answerChannel = args.answerChannel();
        this.clocksCompare = args.clocksCompare();
        this.pairs = pairs;
        this.board = board;
        this.clients = clients;
        this.clock = clock;
        this.observer = observer;
        this.counters = counters;
        answer.instanceId = args.instanceId();
    }

    /**
     * Called by Aeron, on its own thread or on ours: to ask for an answer stream runs Aeron's client for a moment, and that
     * may be in the middle of looking after the sessions. So it may only hand the image over.
     */
    void onImage(Image image) {
        arrived.add(image);
    }

    /** Answers a bounded number of requests. @return how many were read */
    int serve() {
        for (Image image = arrived.poll(); image != null; image = arrived.poll()) {
            sessions.add(new RfqSession(aeron, answerChannel, image, counters));
        }
        for (int i = sessions.size() - 1; i >= 0; i--) {
            if (!sessions.get(i).lookAfter()) {
                sessions.remove(i);
            }
        }
        int read = 0;
        for (int visits = sessions.size(); visits > 0 && read < TURN_LIMIT; visits--) {
            // The first one next turn is the one after the last one now, so a full turn skips nobody for long.
            next = next + 1 < sessions.size() ? next + 1 : 0;
            current = sessions.get(next);
            if (current.isUsable()) {
                current.mark(clock.nanoTime());
                read += current.requests.poll(onRequest, Math.min(SESSION_LIMIT, TURN_LIMIT - read));
            }
        }
        return read;
    }

    private void onRequest(DirectBuffer buffer, int offset, int length, Header header) {
        long started = clock.nanoTime();
        counters.requestsReceived.incrementOrdered();
        if (requestCodec.decode(buffer, offset, length, request) != DecodeResult.OK) {
            // There is no id to answer to.
            counters.requestsUnreadable.incrementOrdered();
            return;
        }
        answer.requestId = request.requestId;
        answer.clientId = request.clientId;
        answer.startTimeNanos = started;
        answer.clientRevision = 0;
        answer.matchCount = 0;
        answer.reason = RfqReason.NONE.id;
        decide(started, current.hasWaited(header.position(), started) > MAX_WAIT_NANOS);
        send();
    }

    private void decide(long now, boolean waitedTooLong) {
        if (!clients.isReady()) {
            answer.status = RfqStatus.NOT_READY.id;
            return;
        }
        RfqReason wrong = request.check(pairs);
        if (wrong != RfqReason.NONE) {
            answer.status = RfqStatus.BAD_REQUEST.id;
            answer.reason = wrong.id;
            return;
        }
        KnownClient client = clients.get(request.clientId);
        if (client == null) {
            answer.status = RfqStatus.UNKNOWN_CLIENT.id;
            return;
        }
        answer.clientRevision = client.record.revision;
        if (waitedTooLong) {
            counters.busyWaiting.incrementOrdered();
            answer.status = RfqStatus.BUSY.id;
        } else if (!client.take(now)) {
            counters.busyOverRate.incrementOrdered();
            answer.status = RfqStatus.BUSY.id;
        } else {
            board.answer(request, client.record, now, answer);
            if (!clocksCompare) {
                hideOtherClocks();
            }
        }
    }

    /** They were read on other machines, so next to our own times they would mean nothing. */
    private void hideOtherClocks() {
        for (int i = 0; i < answer.matchCount; i++) {
            answer.newestSourceTimeNanos[i] = RfqAnswer.UNKNOWN_TIME;
            answer.newestReceiveTimeNanos[i] = RfqAnswer.UNKNOWN_TIME;
            answer.quoteSendTimeNanos[i] = RfqAnswer.UNKNOWN_TIME;
        }
    }

    private void send() {
        if (!current.claim(RfqAnswerCodec.encodedLength(answer.matchCount), claim)) {
            counters.answersDropped.incrementOrdered();
            return;
        }
        answer.sendTimeNanos = clock.nanoTime();
        answerCodec.encode(answer, claim.buffer(), claim.offset());
        claim.commit();
        counters.answered(answer.status).incrementOrdered();
        long stored = answer.matchCount > 0 ? answer.storeTimeNanos[0] : RfqObserver.NO_PRICE;
        observer.onAnswerSent(stored, answer.startTimeNanos, answer.sendTimeNanos);
    }
}
