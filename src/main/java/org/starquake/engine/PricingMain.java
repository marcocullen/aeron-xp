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
import org.starquake.config.ProductConfigs;
import org.starquake.config.TierConfig;
import org.starquake.feed.FeedHandlerMain;
import org.starquake.observe.Observations;
import org.starquake.observe.ProcessKind;
import org.starquake.refdata.ClientTier;
import org.starquake.refdata.LpRegistry;
import org.starquake.refdata.PairRegistry;
import org.starquake.refdata.StandardBands;
import org.starquake.runtime.LowLatency;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * A pricing instance as its own process, with its own Media Driver, standing in for a pricing box. Which pairs it owns is
 * configuration, so several can share the work.
 *
 * <p>The client channel should be a dynamic multi-destination cast, whose control address is this host's own. The
 * internal channel joins the feed handler's: its control address is the feed handler's, and its endpoint is ours. The
 * observation channel is the address of the observation service, which need not be running. The house channel goes to
 * the control service alone: it carries our mid, which no client may see.
 */
public final class PricingMain {
    /** What the simulated client listens to, until it can choose its tier. */
    public static final int CLIENT_STREAM_ID = ClientTier.PLATINUM.streamId;

    // Agrona needs 512 bytes of metadata and 128 of values for each.
    private static final int MAX_COUNTERS = 256;

    /**
     * PLUG IN HERE: the configuration the control service sends. Until the config thread and its map take this one's
     * place, no cell is configured, and without configuration there is no price. So this process reads and conflates,
     * but sends nothing.
     */
    private static final ProductConfigs CONFIGS = new ProductConfigs() {
        @Override
        public TierConfig get(int pairId, int tierId) {
            return null;
        }

        @Override
        public int applyChanges(ChangeListener listener) {
            return 0;
        }
    };

    private PricingMain() {
    }

    public static void main(String[] args) {
        if (args.length != 7) {
            System.err.println("usage: PricingMain <instanceId> <clientChannel> <pairIds> <internalChannel>"
                    + " <observationChannel> <configChannel> <houseChannel>\n"
                    + "pairIds is a list that may hold ranges, such as 1-28 or 1,2,5-9");
            System.exit(1);
        }
        int instanceId = Integer.parseInt(args[0]);
        String clientChannel = args[1];
        ShardConfig shard = ShardConfig.parse(instanceId, args[2]);
        String internalChannel = args[3];
        String observationChannel = args[4];
        String configChannel = args[5];
        String houseChannel = args[6];

        CountersManager countersManager = new CountersManager(
                new UnsafeBuffer(ByteBuffer.allocateDirect(MAX_COUNTERS * CountersReader.METADATA_LENGTH)),
                new UnsafeBuffer(ByteBuffer.allocateDirect(MAX_COUNTERS * CountersReader.COUNTER_LENGTH)));
        PricingCounters counters = new PricingCounters(countersManager);

        ShutdownSignalBarrier barrier = new ShutdownSignalBarrier();
        try (MediaDriver driver = MediaDriver.launch(LowLatency.driverContext());
             Aeron aeron = Aeron.connect(LowLatency.aeronContext(driver));
             Subscription subscription = aeron.addSubscription(internalChannel, FeedHandlerMain.INTERNAL_STREAM_ID);
             Observations observations = Observations.launch(aeron, "engine-" + instanceId, ProcessKind.ENGINE,
                     observationChannel, countersManager);
             AgentRunner runner = new AgentRunner(LowLatency.criticalThreadIdleStrategy(), Throwable::printStackTrace, null,
                     new PricingAgent(shard, PairRegistry.DEFAULT, LpRegistry.DEFAULT.maxLpId(),
                             StandardBands.volumes(),
                             new PricingSteps(new BestPriceAggregator(StandardBands.COUNT), CONFIGS,
                                     publishers(aeron, clientChannel, houseChannel, counters)),
                             SystemNanoClock.INSTANCE, observations.engine(), counters, subscription));
             // Counters can be read from any thread, so reporting stays off the hot one.
             ScheduledExecutorService reporter = Executors.newSingleThreadScheduledExecutor()) {

            AgentRunner.startOnThread(runner);
            System.out.println("Low latency: " + (LowLatency.ON ? "on" : "off"));
            reporter.scheduleAtFixedRate(() -> System.out.println(counters + "\n" + observations.summary()),
                    1, 1, TimeUnit.SECONDS);
            System.out.printf("Pricing instance %d, pairs %s: %s stream %d -> %s, a stream per tier, and House to %s%n",
                    instanceId, args[2], internalChannel, FeedHandlerMain.INTERNAL_STREAM_ID,
                    clientChannel, houseChannel);
            System.out.println("Config from " + configChannel + " is not read yet, so nothing is priced");
            barrier.await();
            reporter.shutdownNow();
            System.out.println(counters);
        }
    }

    /** One publication per tier, in the order of their ids. Closed with the Aeron client. */
    private static List<QuotePublisher> publishers(Aeron aeron, String clientChannel, String houseChannel,
                                                   PricingCounters counters) {
        List<QuotePublisher> publishers = new ArrayList<>();
        for (ClientTier tier : ClientTier.values()) {
            String channel = tier == ClientTier.HOUSE ? houseChannel : clientChannel;
            publishers.add(new AeronQuotePublisher(aeron.addPublication(channel, tier.streamId),
                    SystemNanoClock.INSTANCE, counters));
        }
        return publishers;
    }
}
