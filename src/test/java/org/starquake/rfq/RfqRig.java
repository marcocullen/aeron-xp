package org.starquake.rfq;

import io.aeron.Aeron;
import io.aeron.AeronCounters;
import io.aeron.ExclusivePublication;
import io.aeron.Publication;
import io.aeron.Subscription;
import io.aeron.driver.MediaDriver;
import io.aeron.logbuffer.FragmentHandler;
import org.agrona.concurrent.NanoClock;
import org.agrona.concurrent.UnsafeBuffer;
import org.agrona.concurrent.status.CountersManager;
import org.starquake.FreePort;
import org.starquake.codec.ClientQuote;
import org.starquake.codec.ClientQuoteCodec;
import org.starquake.codec.DecodeResult;
import org.starquake.config.ClientListDigest;
import org.starquake.config.ClientListState;
import org.starquake.config.ClientListStateCodec;
import org.starquake.config.ClientRecord;
import org.starquake.config.ClientRecordCodec;
import org.starquake.config.ClientStreams;
import org.starquake.observe.RfqObserver;
import org.starquake.refdata.ClientTier;
import org.starquake.refdata.PairRegistry;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * An RFQ service with everything around it played by a test: engines and a control service over IPC, and clients over UDP,
 * as response channels need. Unless started, the service moves only in {@link #turn}, and its clock only by hand.
 */
final class RfqRig implements AutoCloseable {
    static final int INSTANCE = 3;
    private static final String TIERS = "aeron:ipc?alias=tiers";
    private static final String CONFIG = "aeron:ipc?alias=config";
    private static final String INSTANCES = "aeron:ipc?alias=instances";

    final CountersManager countersManager = new CountersManager(
            new UnsafeBuffer(ByteBuffer.allocateDirect(64 * 1024)), new UnsafeBuffer(ByteBuffer.allocateDirect(16 * 1024)));
    private final MediaDriver driver = MediaDriver.launch(RfqChannels.driverContext()
            // So that a closed stream can be seen to go.
            .publicationLingerTimeoutNs(1_000_000)
            // Aeron takes 64 MB a term, and three for each stream. Many tests at once would fill the shared memory.
            .ipcTermBufferLength(4 * 1024 * 1024));
    final Aeron aeron = Aeron.connect(new Aeron.Context().aeronDirectoryName(driver.aeronDirectoryName()));
    final String requestChannel = "aeron:udp?endpoint=localhost:" + FreePort.udp();
    private final String answerChannel = "aeron:udp?control-mode=response|control=localhost:" + FreePort.udp();
    final Subscription instances = aeron.addSubscription(INSTANCES, ClientStreams.INSTANCES_STREAM_ID);
    final RfqService service;
    final RfqCounters counters;
    private final List<Session> sessions = new ArrayList<>();
    long now = 1_000_000_000_000L;

    RfqRig() {
        this(true, RfqObserver.NONE);
    }

    RfqRig(boolean clocksCompare, RfqObserver observer) {
        this(clocksCompare, observer, RfqService.RING_CAPACITY);
    }

    RfqRig(boolean clocksCompare, RfqObserver observer, int ringCapacity) {
        service = service(clocksCompare, () -> now, observer, ringCapacity);
        counters = service.counters();
    }

    /** One that reads a real clock, for a service that is started. */
    RfqRig(NanoClock clock) {
        service = service(true, clock, RfqObserver.NONE, RfqService.RING_CAPACITY);
        counters = service.counters();
    }

    private RfqService service(boolean clocksCompare, NanoClock clock, RfqObserver observer, int ringCapacity) {
        return new RfqService(aeron, new RfqServiceArgs(INSTANCE, TIERS, CONFIG, INSTANCES, requestChannel, answerChannel,
                "unused", clocksCompare), PairRegistry.DEFAULT, clock, observer, countersManager, ringCapacity);
    }

    /** One turn of each of the service's threads. */
    void turn() {
        try {
            service.recordAgent().doWork();
            service.serviceAgent().doWork();
        } catch (Exception e) {
            throw new AssertionError(e);
        }
    }

    /** Takes turns, and lets every session that has not stopped read its answers. */
    void await(BooleanSupplier condition) {
        while (!condition.getAsBoolean()) {
            turn();
            for (Session session : sessions) {
                session.read();
            }
            spin();
        }
    }

    /** For a loop that waits: when the test has run out of time, JUnit interrupts it. */
    static void spin() {
        if (Thread.interrupted()) {
            throw new AssertionError("waited in vain");
        }
        Thread.onSpinWait();
    }

    /** Until the service has answered each of these requests, or could not. Then none is counted twice, or not at all. */
    void assertAllAccountedFor(long requests) {
        assertEquals(requests, counters.requestsReceived.get());
        assertEquals(requests, answered() + counters.requestsUnreadable.get() + counters.answersDropped.get());
    }

    long answered() {
        long answered = 0;
        for (RfqStatus status : RfqStatus.values()) {
            answered += counters.answered(status).get();
        }
        return answered;
    }

    /** Has the service hear these, and that there are no others. */
    Control controlWith(ClientRecord... clients) {
        Control control = new Control();
        for (ClientRecord client : clients) {
            control.send(client);
        }
        long lists = service.clientCounters().lists.get();
        control.sendList();
        await(() -> service.clientCounters().lists.get() > lists);
        turn();
        return control;
    }

    Session session() {
        Session session = new Session();
        await(() -> session.requests.isConnected() && session.answers.isConnected());
        return session;
    }

    static void offer(ExclusivePublication to, UnsafeBuffer message, int length) {
        long result;
        do {
            result = to.offer(message, 0, length);
            if (result == Publication.CLOSED || result == Publication.MAX_POSITION_EXCEEDED) {
                throw new AssertionError("offer said " + result);
            }
            if (result < 0) {
                spin();
            }
        } while (result < 0);
    }

    @Override
    public void close() throws Exception {
        service.close();
        aeron.close();
        driver.close();
    }

    /** One run of an engine. */
    final class Engine implements AutoCloseable {
        private final ExclusivePublication[] tiers = new ExclusivePublication[ClientTier.COUNT];
        private final long[] sequences = new long[ClientTier.COUNT];
        private final ClientQuoteCodec codec = new ClientQuoteCodec();
        private final UnsafeBuffer message = new UnsafeBuffer(new byte[1024]);

        Engine() {
            for (int tierId = 1; tierId < tiers.length; tierId++) {
                tiers[tierId] = aeron.addExclusivePublication(TIERS, ClientTier.of(tierId).streamId);
            }
        }

        void send(ClientQuote quote) {
            sendOn(quote.tierId, quote);
        }

        void sendOn(int tierId, ClientQuote quote) {
            quote.sequence = ++sequences[tierId];
            quote.sendTimeNanos = now;
            offer(tiers[tierId], message, codec.encode(quote, message, 0));
        }

        void lose(int tierId, int quotes) {
            sequences[tierId] += quotes;
        }

        ExclusivePublication stream(int tierId) {
            return tiers[tierId];
        }

        @Override
        public void close() {
            for (int tierId = 1; tierId < tiers.length; tierId++) {
                tiers[tierId].close();
            }
        }
    }

    /** One run of the control service. */
    final class Control implements AutoCloseable {
        final ExclusivePublication stream = aeron.addExclusivePublication(CONFIG, ClientStreams.RECORDS_STREAM_ID);
        private final Map<Integer, Long> revisions = new HashMap<>();
        final ClientListDigest digest = new ClientListDigest();
        private final ClientRecordCodec codec = new ClientRecordCodec();
        private final UnsafeBuffer message = new UnsafeBuffer(new byte[2048]);

        void send(ClientRecord client) {
            count(client);
            offer(stream, message, codec.encode(client, message, 0));
        }

        /** As if it had been sent, and lost on the way. */
        void count(ClientRecord client) {
            Long previous = revisions.put(client.clientId, client.revision);
            digest.onRecord(client.clientId, previous == null ? 0 : previous, client.revision);
        }

        void sendList() {
            sendList(ClientListState.CONTROL_SERVICE);
        }

        void sendList(int instanceId) {
            ClientListState list = new ClientListState();
            list.instanceId = instanceId;
            list.clientCount = digest.clientCount();
            list.digest = digest.value();
            list.ready = true;
            new ClientListStateCodec().encode(list, message, 0);
            offer(stream, message, ClientListStateCodec.ENCODED_LENGTH);
        }

        @Override
        public void close() {
            stream.close();
        }
    }

    /** One connection of a client. */
    final class Session implements AutoCloseable {
        private final Subscription answers = aeron.addSubscription(answerChannel, RfqChannels.ANSWER_STREAM_ID);
        final ExclusivePublication requests = aeron.addExclusivePublication(
                RfqChannels.requestsAnsweredOn(requestChannel, answers.registrationId()), RfqChannels.REQUEST_STREAM_ID);
        final List<RfqAnswer> received = new ArrayList<>();
        boolean stopped;
        private final RfqRequestCodec requestCodec = new RfqRequestCodec();
        private final RfqAnswerCodec answerCodec = new RfqAnswerCodec();
        private final UnsafeBuffer message = new UnsafeBuffer(new byte[256]);
        private final FragmentHandler onAnswer = (buffer, offset, length, header) -> {
            RfqAnswer answer = new RfqAnswer();
            assertEquals(DecodeResult.OK, answerCodec.decode(buffer, offset, length, answer));
            received.add(answer);
        };

        private Session() {
            sessions.add(this);
        }

        void send(RfqRequest request) {
            requestCodec.encode(request, message, 0);
            offer(requests, message, RfqRequestCodec.ENCODED_LENGTH);
        }

        /** Sends it and waits for its answer. */
        RfqAnswer ask(RfqRequest request) {
            int before = received.size();
            send(request);
            await(() -> received.size() > before);
            return received.getLast();
        }

        RfqStatus statusOf(RfqRequest request) {
            return RfqStatus.of(ask(request).status);
        }

        void read() {
            if (!stopped) {
                answers.poll(onAnswer, 50);
            }
        }

        int poll(FragmentHandler handler) {
            return answers.poll(handler, 50);
        }

        boolean isOpen() {
            return requests.isConnected() && answers.isConnected();
        }

        @Override
        public void close() {
            sessions.remove(this);
            requests.close();
            answers.close();
        }
    }

    /** How many answer streams the driver has. */
    int answerStreams() {
        int[] count = new int[1];
        aeron.countersReader().forEach((counterId, typeId, key, label) -> {
            // A stream's key is its registration id, its session id and its stream id.
            if (typeId == AeronCounters.DRIVER_SENDER_POSITION_TYPE_ID && key.getInt(12) == RfqChannels.ANSWER_STREAM_ID) {
                count[0]++;
            }
        });
        return count[0];
    }

    /** How far the driver has received a session's requests. */
    long arrivedPosition(Session session) {
        long[] position = new long[1];
        aeron.countersReader().forEach((counterId, typeId, key, label) -> {
            if (typeId == AeronCounters.DRIVER_RECEIVER_HWM_TYPE_ID && key.getInt(8) == session.requests.sessionId()) {
                position[0] = aeron.countersReader().getCounterValue(counterId);
            }
        });
        return position[0];
    }

    /** A connection that the service has not had a turn to see yet. */
    Session newSession() {
        return new Session();
    }
}
