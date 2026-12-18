package org.starquake.vendor;

import io.aeron.Aeron;
import io.aeron.CommonContext;
import io.aeron.Publication;
import io.aeron.Subscription;
import io.aeron.driver.MediaDriver;
import io.aeron.driver.ThreadingMode;
import org.agrona.concurrent.UnsafeBuffer;
import org.agrona.concurrent.status.AtomicCounter;
import org.agrona.concurrent.status.CountersManager;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.starquake.vendor.sbe.MessageHeaderDecoder;
import org.starquake.vendor.sbe.VendorTickDecoder;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

@Timeout(10)
class VendorSimAgentTest {
    private static final List<SimPair> PAIRS = List.of(
            new SimPair("EURUSD", -5, 108_500, 2),
            new SimPair("USDJPY", -3, 150_000, 3));
    private static final List<String> LPS = List.of("LPAA", "LPBB");

    private final CountersManager counters = new CountersManager(
            new UnsafeBuffer(ByteBuffer.allocateDirect(16 * 1024)),
            new UnsafeBuffer(ByteBuffer.allocateDirect(4 * 1024)));
    private final AtomicCounter sent = counters.newCounter("sent");
    private final AtomicCounter dropped = counters.newCounter("dropped");
    private long now;

    private MediaDriver driver;
    private Aeron aeron;

    @BeforeEach
    void startAeron() {
        driver = MediaDriver.launch(new MediaDriver.Context()
                .aeronDirectoryName(CommonContext.generateRandomDirName())
                .threadingMode(ThreadingMode.SHARED)
                .dirDeleteOnShutdown(true));
        aeron = Aeron.connect(new Aeron.Context().aeronDirectoryName(driver.aeronDirectoryName()));
    }

    @AfterEach
    void stopAeron() {
        aeron.close();
        driver.close();
    }

    @Test
    void streamsEveryLpForEveryPairWithContiguousSequences() {
        try (Subscription subscription = aeron.addSubscription("aeron:ipc", 1);
             Publication publication = aeron.addPublication("aeron:ipc", 1)) {
            VendorSimAgent agent = agent(publication, 1_000);
            while (!publication.isConnected()) {
                Thread.onSpinWait();
            }

            for (int i = 0; i < 4; i++) {
                agent.doWork();
                now += 1_000_000;
            }

            MessageHeaderDecoder header = new MessageHeaderDecoder();
            VendorTickDecoder tick = new VendorTickDecoder();
            List<String> received = new ArrayList<>();
            while (received.size() < 4) {
                subscription.poll((buffer, offset, length, h) -> {
                    tick.wrapAndApplyHeader(buffer, offset, header);
                    received.add(tick.sequence() + " " + tick.symbol() + " " + tick.lpCode());
                }, 10);
            }

            assertEquals(List.of("0 EURUSD LPAA", "1 EURUSD LPBB", "2 USDJPY LPAA", "3 USDJPY LPBB"), received);
            assertEquals(4, sent.get());
        }
    }

    @Test
    void sendsNoFasterThanTheConfiguredRate() {
        try (Publication publication = aeron.addPublication("aeron:ipc", 2)) {
            VendorSimAgent agent = agent(publication, 1_000);

            assertEquals(1, agent.doWork());
            assertEquals(0, agent.doWork(), "the next tick is not due yet");
            now += 1_000_000;
            assertEquals(1, agent.doWork());
        }
    }

    @Test
    void countsAndDropsWhenNothingIsListening() {
        try (Publication publication = aeron.addPublication("aeron:ipc", 3)) {
            agent(publication, 1_000).doWork();

            assertEquals(0, sent.get());
            assertEquals(1, dropped.get());
        }
    }

    private VendorSimAgent agent(Publication publication, long messagesPerSecond) {
        return new VendorSimAgent(publication, PAIRS, LPS, 1L, () -> now, messagesPerSecond, sent, dropped);
    }
}
