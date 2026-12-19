package org.starquake.engine;

import io.aeron.Aeron;
import io.aeron.Publication;
import io.aeron.Subscription;
import io.aeron.driver.MediaDriver;
import org.agrona.concurrent.AgentRunner;
import org.agrona.concurrent.ShutdownSignalBarrier;
import org.agrona.concurrent.SystemNanoClock;
import org.agrona.concurrent.UnsafeBuffer;
import org.agrona.concurrent.status.CountersManager;
import org.agrona.concurrent.status.CountersReader;
import org.starquake.feed.FeedHandlerMain;
import org.starquake.observe.Observations;
import org.starquake.observe.ProcessKind;
import org.starquake.refdata.ClientTier;
import org.starquake.refdata.LpRegistry;
import org.starquake.refdata.StandardBands;
import org.starquake.runtime.LowLatency;

import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * A pricing instance as its own process, with its own Media Driver, standing in for a pricing box. Which pairs it owns is
 * configuration, so several can share the work.
 *
 * <p>The client channel should be a dynamic multi-destination cast, whose control address is this host's own. The
 * internal channel joins the feed handler's: its control address is the feed handler's, and its endpoint is ours. The
 * observation channel is the address of the observation service, which need not be running.
 */
public final class PricingMain {
    /** Until prices are made per tier, everyone gets the first tier's stream. */
    public static final int CLIENT_STREAM_ID = ClientTier.PLATINUM.streamId;

    // Agrona needs 512 bytes of metadata and 128 of values for each.
    private static final int MAX_COUNTERS = 256;

    private PricingMain() {
    }

    public static void main(String[] args) {
        if (args.length != 5) {
            System.err.println("usage: PricingMain <instanceId> <clientChannel> <pairId,pairId,...> <internalChannel>"
                    + " <observationChannel>");
            System.exit(1);
        }
        int instanceId = Integer.parseInt(args[0]);
        String clientChannel = args[1];
        int[] pairIds = Arrays.stream(args[2].split(",")).mapToInt(Integer::parseInt).toArray();
        String internalChannel = args[3];
        String observationChannel = args[4];

        ShardConfig shard = new ShardConfig(instanceId, pairIds);
        CountersManager countersManager = new CountersManager(
                new UnsafeBuffer(ByteBuffer.allocateDirect(MAX_COUNTERS * CountersReader.METADATA_LENGTH)),
                new UnsafeBuffer(ByteBuffer.allocateDirect(MAX_COUNTERS * CountersReader.COUNTER_LENGTH)));
        PricingCounters counters = new PricingCounters(countersManager);

        ShutdownSignalBarrier barrier = new ShutdownSignalBarrier();
        try (MediaDriver driver = MediaDriver.launch(LowLatency.driverContext());
             Aeron aeron = Aeron.connect(LowLatency.aeronContext(driver));
             Subscription subscription = aeron.addSubscription(internalChannel, FeedHandlerMain.INTERNAL_STREAM_ID);
             Publication publication = aeron.addPublication(clientChannel, CLIENT_STREAM_ID);
             Observations observations = Observations.launch(aeron, "engine-" + instanceId, ProcessKind.ENGINE,
                     observationChannel, countersManager);
             AgentRunner runner = new AgentRunner(LowLatency.criticalThreadIdleStrategy(), Throwable::printStackTrace, null,
                     new PricingAgent(shard, LpRegistry.DEFAULT.maxLpId(), StandardBands.volumes(),
                             new PricingSteps(new BestPriceAggregator(StandardBands.COUNT), new PassThroughPricer(),
                                     new AeronQuotePublisher(publication, SystemNanoClock.INSTANCE, counters)),
                             SystemNanoClock.INSTANCE, observations.engine(), counters, subscription));
             // Counters can be read from any thread, so reporting stays off the hot one.
             ScheduledExecutorService reporter = Executors.newSingleThreadScheduledExecutor()) {

            AgentRunner.startOnThread(runner);
            System.out.println("Low latency: " + (LowLatency.ON ? "on" : "off"));
            reporter.scheduleAtFixedRate(() -> System.out.println(counters + "\n" + observations.summary()),
                    1, 1, TimeUnit.SECONDS);
            System.out.printf("Pricing instance %d, pairs %s: %s stream %d -> %s stream %d%n",
                    instanceId, args[2], internalChannel, FeedHandlerMain.INTERNAL_STREAM_ID,
                    clientChannel, CLIENT_STREAM_ID);
            barrier.await();
            reporter.shutdownNow();
            System.out.println(counters);
        }
    }
}
