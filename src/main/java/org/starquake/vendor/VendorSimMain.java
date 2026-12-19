package org.starquake.vendor;

import io.aeron.Aeron;
import io.aeron.Publication;
import io.aeron.driver.MediaDriver;
import org.agrona.concurrent.AgentRunner;
import org.agrona.concurrent.ShutdownSignalBarrier;
import org.agrona.concurrent.SystemNanoClock;
import org.agrona.concurrent.UnsafeBuffer;
import org.agrona.concurrent.status.AtomicCounter;
import org.agrona.concurrent.status.CountersManager;
import org.starquake.runtime.LowLatency;

import java.nio.ByteBuffer;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * The simulated vendor as its own process, with its own Media Driver, standing in for a host we do not control.
 * Optional arguments: ticks per second on average, then the channel to publish on, which is the address the feed
 * handler listens at.
 */
public final class VendorSimMain {
    private static final String DEFAULT_CHANNEL = "aeron:udp?endpoint=localhost:40001";
    private static final int STREAM_ID = 1001;
    private static final long DEFAULT_TICKS_PER_SECOND = 200_000;

    private VendorSimMain() {
    }

    public static void main(String[] args) {
        long ticksPerSecond = args.length > 0 ? Long.parseLong(args[0]) : DEFAULT_TICKS_PER_SECOND;
        String channel = args.length > 1 ? args[1] : DEFAULT_CHANNEL;

        CountersManager counters = new CountersManager(
                new UnsafeBuffer(ByteBuffer.allocateDirect(16 * 1024)),
                new UnsafeBuffer(ByteBuffer.allocateDirect(4 * 1024)));
        AtomicCounter sent = counters.newCounter("ticks sent");
        AtomicCounter dropped = counters.newCounter("ticks dropped");

        ShutdownSignalBarrier barrier = new ShutdownSignalBarrier();
        try (MediaDriver driver = MediaDriver.launch(LowLatency.driverContext());
             Aeron aeron = Aeron.connect(LowLatency.aeronContext(driver));
             Publication publication = aeron.addPublication(channel, STREAM_ID);
             AgentRunner runner = new AgentRunner(LowLatency.criticalThreadIdleStrategy(), Throwable::printStackTrace, null,
                     new VendorSimAgent(publication, 1L, SystemNanoClock.INSTANCE, ticksPerSecond, sent, dropped));
             // Counters can be read from any thread, so reporting stays off the sending one.
             ScheduledExecutorService reporter = Executors.newSingleThreadScheduledExecutor()) {

            AgentRunner.startOnThread(runner);
            System.out.println("Low latency: " + (LowLatency.ON ? "on" : "off"));
            reporter.scheduleAtFixedRate(() -> print(sent, dropped), 1, 1, TimeUnit.SECONDS);
            System.out.printf("Vendor sim: %d ticks/s to %s stream %d (dropped until something subscribes)%n",
                    ticksPerSecond, channel, STREAM_ID);
            barrier.await();
            reporter.shutdownNow();
            print(sent, dropped);
        }
    }

    private static void print(AtomicCounter sent, AtomicCounter dropped) {
        System.out.printf("sent=%d dropped=%d%n", sent.get(), dropped.get());
    }
}
