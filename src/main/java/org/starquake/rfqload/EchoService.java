package org.starquake.rfqload;

import io.aeron.Aeron;
import io.aeron.ExclusivePublication;
import io.aeron.Image;
import io.aeron.Publication;
import io.aeron.Subscription;
import io.aeron.logbuffer.FragmentHandler;
import io.aeron.logbuffer.Header;
import org.agrona.DirectBuffer;
import org.agrona.collections.Int2ObjectHashMap;
import org.agrona.concurrent.Agent;
import org.agrona.concurrent.AgentRunner;
import org.agrona.concurrent.UnsafeBuffer;
import org.starquake.codec.DecodeResult;
import org.starquake.refdata.CurrencyCode;
import org.starquake.refdata.PairRegistry;
import org.starquake.rfq.AeronRfqClient;
import org.starquake.rfq.RfqAnswer;
import org.starquake.rfq.RfqAnswerCodec;
import org.starquake.rfq.RfqChannels;
import org.starquake.rfq.RfqRequest;
import org.starquake.rfq.RfqRequestCodec;
import org.starquake.rfq.RfqStatus;

import java.util.concurrent.ConcurrentLinkedQueue;

/**
 * Answers every request at once, with one match that has no meaning. It stands in for the service when we want to know
 * how fast the simulator itself is. It has a thread of its own, as a service would.
 */
final class EchoService implements Agent, AutoCloseable {
    private static final int FRAGMENT_LIMIT = 64;

    private final int instanceId;
    private final String answerChannel;
    private final Aeron aeron;
    private final Subscription requests;
    private final AgentRunner runner;
    private final ConcurrentLinkedQueue<Image> arrived = new ConcurrentLinkedQueue<>();
    private final ConcurrentLinkedQueue<Image> gone = new ConcurrentLinkedQueue<>();
    private final Int2ObjectHashMap<ExclusivePublication> sessions = new Int2ObjectHashMap<>();

    private final FragmentHandler handler = this::onRequest;
    private final RfqRequestCodec requestCodec = new RfqRequestCodec();
    private final RfqAnswerCodec answerCodec = new RfqAnswerCodec();
    private final RfqRequest request = new RfqRequest();
    private final RfqAnswer answer = new RfqAnswer();
    private final UnsafeBuffer buffer = new UnsafeBuffer(new byte[RfqAnswerCodec.MAX_ENCODED_LENGTH]);

    private volatile Throwable failure;

    /** @param aeron of a Media Driver of its own. The caller closes it */
    EchoService(int instanceId, AeronRfqClient.Instance at, Aeron aeron) {
        this.aeron = aeron;
        this.instanceId = instanceId;
        answerChannel = at.answerChannel();
        requests = aeron.addSubscription(at.requestChannel(), RfqChannels.REQUEST_STREAM_ID, arrived::add, gone::add);
        runner = new AgentRunner(RfqChannels.idleStrategy(), this::onError, null, this);
        AgentRunner.startOnThread(runner);
    }

    private void onError(Throwable error) {
        error.printStackTrace();
        failure = error;
    }

    /** The latest error on its thread, or null if there was none. */
    Throwable failure() {
        return failure;
    }

    @Override
    public int doWork() {
        for (Image image = arrived.poll(); image != null; image = arrived.poll()) {
            sessions.put(image.sessionId(), aeron.addExclusivePublication(
                    RfqChannels.answersTo(answerChannel, image.correlationId()), RfqChannels.ANSWER_STREAM_ID));
        }
        for (Image image = gone.poll(); image != null; image = gone.poll()) {
            ExclusivePublication answers = sessions.remove(image.sessionId());
            if (answers != null) {
                answers.close();
            }
        }
        return requests.poll(handler, FRAGMENT_LIMIT);
    }

    private void onRequest(DirectBuffer from, int offset, int length, Header header) {
        ExclusivePublication answers = sessions.get(header.sessionId());
        if (answers == null || requestCodec.decode(from, offset, length, request) != DecodeResult.OK) {
            return;
        }
        long now = System.nanoTime();
        answer.requestId = request.requestId;
        answer.clientId = request.clientId;
        answer.instanceId = instanceId;
        answer.status = RfqStatus.QUOTED.id;
        answer.startTimeNanos = now;
        answer.sendTimeNanos = now;
        answer.matchCount = 1;
        answer.pairIds[0] = pairFor(request);
        answer.bids[0] = 100_000_000;
        answer.asks[0] = 100_001_000;
        answer.volumes[0] = request.amount;
        answer.newestSourceTimeNanos[0] = now;
        answer.newestReceiveTimeNanos[0] = now;
        answer.quoteSendTimeNanos[0] = now;
        answer.storeTimeNanos[0] = now;
        int answerLength = answerCodec.encode(answer, buffer, 0);
        if (answers.offer(buffer, 0, answerLength) == Publication.ADMIN_ACTION) {
            answers.offer(buffer, 0, answerLength);
        }
    }

    /** The first that fits. */
    private static int pairFor(RfqRequest request) {
        int pairId = Math.max(1, request.pairId);
        while (request.baseCurrency != CurrencyCode.NONE
                && PairRegistry.DEFAULT.baseCurrency(pairId) != request.baseCurrency) {
            pairId++;
        }
        return pairId;
    }

    @Override
    public String roleName() {
        return "rfq-echo";
    }

    @Override
    public void close() {
        runner.close();
    }
}
