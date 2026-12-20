package org.starquake.rfq;

import io.aeron.Aeron;
import io.aeron.driver.MediaDriver;
import org.agrona.concurrent.ShutdownSignalBarrier;
import org.agrona.concurrent.SystemNanoClock;
import org.agrona.concurrent.UnsafeBuffer;
import org.agrona.concurrent.status.CountersManager;
import org.agrona.concurrent.status.CountersReader;
import org.starquake.observe.Observations;
import org.starquake.observe.ProcessKind;
import org.starquake.refdata.PairRegistry;
import org.starquake.runtime.WatchedIdle;

import java.nio.ByteBuffer;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * An RFQ instance as its own process, with its own Media Driver. Any number can run side by side: each hears every price
 * and every client, so each can answer everything. The addresses are in docs/RFQ.md.
 *
 * <p>A request says who the client is, and we believe it. So the request address must not be open to anyone but the
 * gateways that have checked.
 *
 * <p>No thread here spins, whatever {@code LOW_LATENCY} says: an instance stands beside the price's path, not on it.
 */
public final class RfqServiceMain {
    // Agrona needs 512 bytes of metadata and 128 of values for each.
    private static final int MAX_COUNTERS = 256;

    private RfqServiceMain() {
    }

    public static void main(String[] args) throws Exception {
        RfqServiceArgs service = parseOrExit(args);
        CountersManager countersManager = new CountersManager(
                new UnsafeBuffer(ByteBuffer.allocateDirect(MAX_COUNTERS * CountersReader.METADATA_LENGTH)),
                new UnsafeBuffer(ByteBuffer.allocateDirect(MAX_COUNTERS * CountersReader.COUNTER_LENGTH)));

        WatchedIdle driverIdle = new WatchedIdle(RfqChannels.idleStrategy(),
                countersManager.newCounter(RfqCounters.DRIVER_WORKING_NANOS));
        ShutdownSignalBarrier barrier = new ShutdownSignalBarrier();
        try (MediaDriver driver = MediaDriver.launch(RfqChannels.driverContext().sharedIdleStrategy(driverIdle));
             Aeron aeron = Aeron.connect(new Aeron.Context().aeronDirectoryName(driver.aeronDirectoryName()));
             Observations observations = Observations.launch(aeron, "rfq-" + service.instanceId(), ProcessKind.RFQ,
                     service.observationChannel(), countersManager);
             RfqService rfq = new RfqService(aeron, service, PairRegistry.DEFAULT, SystemNanoClock.INSTANCE,
                     observations.rfq(), countersManager);
             // Counters can be read from any thread, so reporting stays off the one that answers.
             ScheduledExecutorService reporter = Executors.newSingleThreadScheduledExecutor()) {
            rfq.start();
            reporter.scheduleAtFixedRate(() -> System.out.println(rfq.counters() + "\n" + rfq.clientCounters() + "\n"
                    + observations.summary()), 1, 1, TimeUnit.SECONDS);
            System.out.printf("RFQ instance %d: requests on %s stream %d, prices from %s%n", service.instanceId(),
                    service.requestChannel(), RfqChannels.REQUEST_STREAM_ID, service.clientChannel());
            System.out.println("Not ready until every client is heard of on " + service.configChannel());
            barrier.await();
            reporter.shutdownNow();
            System.out.println(rfq.counters());
        }
    }

    private static RfqServiceArgs parseOrExit(String[] args) {
        try {
            return RfqServiceArgs.parse(args);
        } catch (IllegalArgumentException e) {
            System.err.println(e.getMessage() + "\n" + RfqServiceArgs.USAGE);
            System.exit(1);
            throw e;
        }
    }
}
