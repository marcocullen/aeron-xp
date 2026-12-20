package org.starquake.rfq;

import io.aeron.Aeron;
import io.aeron.ExclusivePublication;
import io.aeron.Image;
import io.aeron.Publication;
import io.aeron.Subscription;
import io.aeron.driver.MediaDriver;
import org.agrona.concurrent.UnsafeBuffer;
import org.starquake.FreePort;
import org.starquake.codec.DecodeResult;
import org.starquake.refdata.CurrencyCode;
import org.starquake.refdata.PairRegistry;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.HashMap;
import java.util.Map;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;

/**
 * An RFQ instance that does what a test tells it to, over real response channels and with a Media Driver of its own. It
 * moves only in {@link #serve}.
 */
public final class FakeRfqService implements AutoCloseable {
    /** What to do with a request. */
    @FunctionalInterface
    public interface Behaviour {
        void onRequest(RfqRequest request, Session session);
    }

    /** Where a request came from. */
    public final class Session {
        private final ExclusivePublication answers;
        /** Encoded, in order. They wait for room, or for the connection. */
        private final Deque<UnsafeBuffer> waiting = new ArrayDeque<>();

        private Session(ExclusivePublication answers) {
            this.answers = answers;
        }

        /**
         * Never waits for room: the client that has to make it often has its turns on this same thread, so that would be
         * for ever. What does not fit goes out in a later {@link #serve}.
         */
        public void send(RfqAnswer answer) {
            UnsafeBuffer buffer = new UnsafeBuffer(new byte[RfqAnswerCodec.encodedLength(answer.matchCount)]);
            new RfqAnswerCodec().encode(answer, buffer, 0);
            waiting.add(buffer);
            sendWaiting();
        }

        private void sendWaiting() {
            while (!waiting.isEmpty() && offer(waiting.getFirst())) {
                waiting.removeFirst();
            }
        }

        private boolean offer(UnsafeBuffer answer) {
            long result = answers.offer(answer, 0, answer.capacity());
            // Aeron may only have been moving to its next buffer.
            return result > 0 || result == Publication.ADMIN_ACTION && answers.offer(answer, 0, answer.capacity()) > 0;
        }
    }

    public final AeronRfqClient.Instance at;
    public Behaviour behaviour = (request, session) -> session.send(quoted(request));
    public long requestCount;

    private final int instanceId;
    private final MediaDriver driver = MediaDriver.launch(RfqChannels.driverContext());
    private final Aeron aeron = Aeron.connect(new Aeron.Context().aeronDirectoryName(driver.aeronDirectoryName()));
    private final Queue<Image> arrived = new ConcurrentLinkedQueue<>();
    private final Map<Integer, Session> sessions = new HashMap<>();
    private final Subscription requests;

    public FakeRfqService(int instanceId) {
        this(instanceId, new AeronRfqClient.Instance("aeron:udp?endpoint=localhost:" + FreePort.udp(),
                "aeron:udp?control-mode=response|term-length=512k|control=localhost:" + FreePort.udp()));
    }

    public FakeRfqService(int instanceId, AeronRfqClient.Instance at) {
        this.instanceId = instanceId;
        this.at = at;
        requests = aeron.addSubscription(at.requestChannel(), RfqChannels.REQUEST_STREAM_ID, arrived::add, image -> { });
    }

    /** Meets new sessions, sends what had to wait, and handles what has arrived. */
    public void serve() {
        sessions.values().forEach(Session::sendWaiting);
        for (Image image = arrived.poll(); image != null; image = arrived.poll()) {
            sessions.put(image.sessionId(), new Session(aeron.addExclusivePublication(
                    RfqChannels.answersTo(at.answerChannel(), image.correlationId()), RfqChannels.ANSWER_STREAM_ID)));
        }
        requests.poll((buffer, offset, length, header) -> {
            RfqRequest request = new RfqRequest();
            if (new RfqRequestCodec().decode(buffer, offset, length, request) != DecodeResult.OK) {
                throw new AssertionError("not a request");
            }
            requestCount++;
            behaviour.onRequest(request, sessions.get(header.sessionId()));
        }, 50);
    }

    /** Whether it can answer as many sessions as this. */
    public boolean hasSessions(int count) {
        return sessions.values().stream().filter(session -> session.answers.isConnected()).count() >= count;
    }

    /** One match, whose size is the amount asked for, so that a test can tell which request it answers. */
    public RfqAnswer quoted(RfqRequest request) {
        RfqAnswer answer = answer(request, RfqStatus.QUOTED);
        answer.matchCount = 1;
        answer.pairIds[0] = Math.max(1, request.pairId);
        while (request.baseCurrency != CurrencyCode.NONE
                && PairRegistry.DEFAULT.baseCurrency(answer.pairIds[0]) != request.baseCurrency) {
            answer.pairIds[0]++;
        }
        answer.volumes[0] = request.amount;
        answer.bids[0] = 100_000_000;
        answer.asks[0] = 100_001_000;
        return answer;
    }

    public RfqAnswer answer(RfqRequest request, RfqStatus status) {
        RfqAnswer answer = new RfqAnswer();
        answer.requestId = request.requestId;
        answer.clientId = request.clientId;
        answer.instanceId = instanceId;
        answer.status = status.id;
        return answer;
    }

    /** Like a process that ends: from now on, nothing. */
    @Override
    public void close() {
        aeron.close();
        driver.close();
    }
}
