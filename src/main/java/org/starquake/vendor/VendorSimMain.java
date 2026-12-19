package org.starquake.vendor;

import io.aeron.Aeron;
import io.aeron.CommonContext;
import io.aeron.Publication;
import io.aeron.driver.MediaDriver;
import io.aeron.driver.ThreadingMode;
import org.agrona.concurrent.AgentRunner;
import org.agrona.concurrent.BackoffIdleStrategy;
import org.agrona.concurrent.ShutdownSignalBarrier;
import org.agrona.concurrent.SystemNanoClock;
import org.agrona.concurrent.UnsafeBuffer;
import org.agrona.concurrent.status.AtomicCounter;
import org.agrona.concurrent.status.CountersManager;

import java.nio.ByteBuffer;
import java.util.List;

/**
 * The simulated vendor as its own process, with its own Media Driver, standing in for a host we do not control. Optional
 * arguments: messages per second, then the channel to publish on, which is the address the feed handler listens at.
 */
public final class VendorSimMain {
    private static final String DEFAULT_CHANNEL = "aeron:udp?endpoint=localhost:40001";
    private static final int STREAM_ID = 1001;

    private static final List<SimPair> PAIRS = List.of(
            new SimPair("EURUSD", -5, 108_500, 2),
            new SimPair("GBPUSD", -5, 127_000, 4),
            new SimPair("USDJPY", -3, 150_000, 3),
            new SimPair("AUDUSD", -5, 66_000, 3));
    private static final List<String> LP_CODES = List.of("LPAA", "LPBB", "LPCC");

    private VendorSimMain() {
    }

    public static void main(String[] args) {
        long messagesPerSecond = args.length > 0 ? Long.parseLong(args[0]) : 1_000;
        String channel = args.length > 1 ? args[1] : DEFAULT_CHANNEL;

        CountersManager counters = new CountersManager(
                new UnsafeBuffer(ByteBuffer.allocateDirect(16 * 1024)),
                new UnsafeBuffer(ByteBuffer.allocateDirect(4 * 1024)));
        AtomicCounter sent = counters.newCounter("ticks sent");
        AtomicCounter dropped = counters.newCounter("ticks dropped");

        MediaDriver.Context driverContext = new MediaDriver.Context()
                .aeronDirectoryName(CommonContext.generateRandomDirName())
                .threadingMode(ThreadingMode.SHARED)
                .dirDeleteOnShutdown(true);

        ShutdownSignalBarrier barrier = new ShutdownSignalBarrier();
        try (MediaDriver driver = MediaDriver.launch(driverContext);
             Aeron aeron = Aeron.connect(new Aeron.Context().aeronDirectoryName(driver.aeronDirectoryName()));
             Publication publication = aeron.addPublication(channel, STREAM_ID);
             AgentRunner runner = new AgentRunner(new BackoffIdleStrategy(), Throwable::printStackTrace, null,
                     new VendorSimAgent(publication, PAIRS, LP_CODES, 1L, SystemNanoClock.INSTANCE,
                             messagesPerSecond, sent, dropped))) {

            AgentRunner.startOnThread(runner);
            System.out.printf("Vendor sim: %d msg/s to %s stream %d (dropped until something subscribes)%n",
                    messagesPerSecond, channel, STREAM_ID);
            barrier.await();
            System.out.printf("sent=%d dropped=%d%n", sent.get(), dropped.get());
        }
    }
}
