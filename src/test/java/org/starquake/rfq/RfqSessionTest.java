package org.starquake.rfq;

import io.aeron.Aeron;
import io.aeron.AeronCounters;
import io.aeron.Subscription;
import io.aeron.driver.MediaDriver;
import io.aeron.driver.ThreadingMode;
import org.agrona.concurrent.UnsafeBuffer;
import org.agrona.concurrent.status.CountersManager;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.starquake.FreePort;

import java.nio.ByteBuffer;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** With the driver's steps taken by the test, so that it answers no sooner than we want. */
@Timeout(20)
class RfqSessionTest {
    /** If it were forgotten now, the driver would still open its stream, and nobody would ever close it. */
    @Test
    void oneThatLeavesWhileItsAnswerStreamIsBeingOpenedIsKeptUntilThatCanBeClosed() {
        String requestChannel = "aeron:udp?endpoint=localhost:" + FreePort.udp();
        String answerChannel = "aeron:udp?control-mode=response|control=localhost:" + FreePort.udp();
        RfqCounters counters = new RfqCounters(new CountersManager(new UnsafeBuffer(ByteBuffer.allocateDirect(64 * 1024)),
                new UnsafeBuffer(ByteBuffer.allocateDirect(16 * 1024))));
        try (MediaDriver driver = MediaDriver.launch(RfqChannels.driverContext()
                .threadingMode(ThreadingMode.INVOKER).publicationLingerTimeoutNs(1_000_000));
             Aeron aeron = Aeron.connect(new Aeron.Context().aeronDirectoryName(driver.aeronDirectoryName())
                     .driverAgentInvoker(driver.sharedAgentInvoker()).useConductorAgentInvoker(true))) {
            Subscription requests = aeron.addSubscription(requestChannel, RfqChannels.REQUEST_STREAM_ID);
            Subscription answers = aeron.addSubscription(answerChannel, RfqChannels.ANSWER_STREAM_ID);
            aeron.addExclusivePublication(RfqChannels.requestsAnsweredOn(requestChannel, answers.registrationId()),
                    RfqChannels.REQUEST_STREAM_ID);
            while (requests.hasNoImages()) {
                step(driver, aeron);
            }
            RfqSession session = new RfqSession(aeron, answerChannel, requests.imageAtIndex(0), counters);
            assertTrue(session.lookAfter(), "asks for the stream");
            requests.close();
            assertTrue(session.requests.isClosed());

            assertTrue(session.lookAfter(), "the driver has not answered yet");
            while (!hasAnswerStream(aeron)) {
                step(driver, aeron);
            }
            while (session.lookAfter()) {
                step(driver, aeron);
            }
            while (hasAnswerStream(aeron)) {
                step(driver, aeron);
            }
            assertFalse(session.isUsable());
        }
    }

    private static void step(MediaDriver driver, Aeron aeron) {
        driver.sharedAgentInvoker().invoke();
        aeron.conductorAgentInvoker().invoke();
        RfqRig.spin();
    }

    private static boolean hasAnswerStream(Aeron aeron) {
        boolean[] found = new boolean[1];
        aeron.countersReader().forEach((counterId, typeId, key, label) ->
                // A stream's key is its registration id, its session id and its stream id.
                found[0] |= typeId == AeronCounters.DRIVER_SENDER_POSITION_TYPE_ID
                        && key.getInt(12) == RfqChannels.ANSWER_STREAM_ID);
        return found[0];
    }
}
