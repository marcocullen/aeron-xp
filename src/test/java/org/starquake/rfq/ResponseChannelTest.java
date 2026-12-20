package org.starquake.rfq;

import io.aeron.Aeron;
import io.aeron.ExclusivePublication;
import io.aeron.Image;
import io.aeron.Publication;
import io.aeron.Subscription;
import io.aeron.driver.MediaDriver;
import org.agrona.concurrent.UnsafeBuffer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.starquake.FreePort;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.function.BooleanSupplier;
import java.util.stream.LongStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Proves what the whole request for quote design stands on: with Aeron's response channels, over UDP and between two
 * Media Drivers, each session gets its own answers and nobody else's.
 *
 * <p>The client first subscribes for answers, then names that subscription in the channel of its requests. The service
 * names the request's image in the channel of its answers. So neither side ever handles an address of the other.
 */
@Timeout(30)
class ResponseChannelTest {
    private static final int REQUESTS = RfqChannels.REQUEST_STREAM_ID;
    private static final int ANSWERS = RfqChannels.ANSWER_STREAM_ID;

    private final String requestChannel = "aeron:udp?endpoint=localhost:" + FreePort.udp();
    private final String answerChannel = "aeron:udp?control-mode=response|control=localhost:" + FreePort.udp();

    private MediaDriver serviceDriver;
    private MediaDriver clientDriver;
    private Aeron service;
    private Aeron clients;
    private Subscription requests;
    private final ConcurrentLinkedQueue<Image> arrived = new ConcurrentLinkedQueue<>();
    private final Map<Integer, ExclusivePublication> answersBySession = new HashMap<>();

    @BeforeEach
    void startTheService() {
        serviceDriver = driver();
        clientDriver = driver();
        service = connect(serviceDriver);
        clients = connect(clientDriver);
        requests = service.addSubscription(requestChannel, REQUESTS, arrived::add, image -> { });
    }

    @AfterEach
    void stop() {
        clients.close();
        service.close();
        clientDriver.close();
        serviceDriver.close();
    }

    @Test
    void twoSessionsGetOnlyTheirOwnAnswers() {
        Session one = new Session();
        Session two = new Session();
        awaitAnswerStreams(2, one, two);

        // Interleaved, and with the same request ids, so nothing but the session tells them apart.
        for (long id = 1; id <= 200; id++) {
            one.ask(1_000_000 + id);
            two.ask(2_000_000 + id);
            serve();
            one.read();
            two.read();
        }
        await(() -> one.received.size() >= 200 && two.received.size() >= 200, one, two);
        // A little longer, for an answer that went the wrong way as well.
        long until = System.nanoTime() + 200_000_000;
        await(() -> System.nanoTime() - until > 0, one, two);

        assertEquals(LongStream.rangeClosed(1, 200).map(id -> -(1_000_000 + id)).boxed().toList(), one.received);
        assertEquals(LongStream.rangeClosed(1, 200).map(id -> -(2_000_000 + id)).boxed().toList(), two.received);
    }

    @Test
    void aSessionThatStopsReadingDoesNotHoldUpTheOther() {
        Session stuck = new Session();
        Session good = new Session();
        awaitAnswerStreams(2, stuck, good);

        ExclusivePublication toStuck = answersBySession.get(stuck.requests.sessionId());
        UnsafeBuffer message = new UnsafeBuffer(new byte[1024]);
        // Nobody reads it, so its window closes.
        await(() -> toStuck.offer(message) == Publication.BACK_PRESSURED);

        good.ask(7);
        await(() -> !good.received.isEmpty(), good);
        assertEquals(List.of(-7L), good.received);
        // The driver may have sent some more of what was waiting, which makes room. But it is stuck for good once half a
        // term waits, and the window of the session that does not read is full.
        await(() -> toStuck.offer(message) == Publication.BACK_PRESSURED);
        assertTrue(toStuck.position() <= toStuck.termBufferLength() / 2 + 256 * 1024, "still stuck");
    }

    @Test
    void aSessionThatComesBackGetsANewAnswerStream() {
        Session first = new Session();
        awaitAnswerStreams(1, first);
        int firstId = first.requests.sessionId();
        first.close();
        ExclusivePublication toFirst = answersBySession.get(firstId);
        await(() -> !toFirst.isConnected());

        Session second = new Session();
        await(() -> answersBySession.containsKey(second.requests.sessionId())
                && answersBySession.get(second.requests.sessionId()).isConnected() && second.requests.isConnected());
        second.ask(9);
        await(() -> !second.received.isEmpty(), second);

        assertEquals(List.of(-9L), second.received);
        // The first one's answer stream may say that it is connected again: the two share a control address. It takes
        // nothing, and the second session never hears from it. So a service must close it with the image of the
        // requests, and not go by isConnected.
        UnsafeBuffer stray = new UnsafeBuffer(new byte[Long.BYTES]);
        long until = System.nanoTime() + 500_000_000;
        await(() -> {
            assertTrue(toFirst.offer(stray) < 0, "an answer for a session that has gone");
            return System.nanoTime() - until > 0;
        }, second);
        assertEquals(List.of(-9L), second.received);
        assertTrue(first.received.isEmpty());
    }

    private void awaitAnswerStreams(int count, Session... sessions) {
        await(() -> answersBySession.size() == count
                && answersBySession.values().stream().allMatch(ExclusivePublication::isConnected)
                && List.of(sessions).stream().allMatch(s -> s.requests.isConnected() && s.answers.isConnected()));
    }

    /** What the service does each turn: meet new sessions, and answer each request with its negative. */
    private void serve() {
        for (Image image = arrived.poll(); image != null; image = arrived.poll()) {
            answersBySession.put(image.sessionId(), service.addExclusivePublication(
                    RfqChannels.answersTo(answerChannel, image.correlationId()), ANSWERS));
        }
        requests.poll((buffer, offset, length, header) -> {
            UnsafeBuffer answer = new UnsafeBuffer(new byte[Long.BYTES]);
            answer.putLong(0, -buffer.getLong(offset));
            ExclusivePublication to = answersBySession.get(header.sessionId());
            assertTrue(to.offer(answer) > 0, "one small answer fits");
        }, 10);
    }

    private void await(BooleanSupplier condition, Session... reading) {
        while (!condition.getAsBoolean()) {
            serve();
            for (Session session : reading) {
                session.read();
            }
            Thread.onSpinWait();
        }
    }

    private static MediaDriver driver() {
        return MediaDriver.launch(RfqChannels.driverContext());
    }

    private static Aeron connect(MediaDriver driver) {
        return Aeron.connect(new Aeron.Context().aeronDirectoryName(driver.aeronDirectoryName()));
    }

    private final class Session {
        private final Subscription answers = clients.addSubscription(answerChannel, ANSWERS);
        private final ExclusivePublication requests = clients.addExclusivePublication(
                RfqChannels.requestsAnsweredOn(requestChannel, answers.registrationId()), REQUESTS);
        private final List<Long> received = new ArrayList<>();
        private final UnsafeBuffer request = new UnsafeBuffer(new byte[Long.BYTES]);

        void ask(long id) {
            request.putLong(0, id);
            while (requests.offer(request) < 0) {
                serve();
            }
        }

        void read() {
            answers.poll((buffer, offset, length, header) -> received.add(buffer.getLong(offset)), 10);
        }

        void close() {
            requests.close();
            answers.close();
        }
    }
}
