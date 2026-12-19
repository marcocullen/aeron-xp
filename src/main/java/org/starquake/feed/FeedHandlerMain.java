package org.starquake.feed;

import io.aeron.Aeron;
import io.aeron.CommonContext;
import io.aeron.Publication;
import io.aeron.Subscription;
import io.aeron.driver.MediaDriver;
import io.aeron.driver.ThreadingMode;
import org.agrona.concurrent.AgentRunner;
import org.agrona.concurrent.BackoffIdleStrategy;
import org.agrona.concurrent.ShutdownSignalBarrier;
import org.agrona.concurrent.SystemNanoClock;
import org.agrona.concurrent.UnsafeBuffer;
import org.agrona.concurrent.status.CountersManager;
import org.starquake.refdata.LpRegistry;
import org.starquake.refdata.PairRegistry;

import java.nio.ByteBuffer;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * The feed handler as its own process, with its own Media Driver, standing in for the landing host. Which vendor it serves
 * is configuration: the feed id, and the channel and stream to find the vendor on.
 */
public final class FeedHandlerMain {
    /** Dynamic multi-destination cast: each subscriber adds itself, and the publisher sends to all of them. */
    public static final String INTERNAL_CHANNEL = "aeron:udp?control=localhost:40002|control-mode=dynamic";
    public static final int INTERNAL_STREAM_ID = 2001;

    private FeedHandlerMain() {
    }

    public static void main(String[] args) {
        if (args.length != 3) {
            System.err.println("usage: FeedHandlerMain <feedId> <vendorChannel> <vendorStreamId>");
            System.exit(1);
        }
        int feedId = Integer.parseInt(args[0]);
        String vendorChannel = args[1];
        int vendorStreamId = Integer.parseInt(args[2]);

        FeedCounters counters = new FeedCounters(new CountersManager(
                new UnsafeBuffer(ByteBuffer.allocateDirect(16 * 1024)),
                new UnsafeBuffer(ByteBuffer.allocateDirect(4 * 1024))));

        MediaDriver.Context driverContext = new MediaDriver.Context()
                .aeronDirectoryName(CommonContext.generateRandomDirName())
                .threadingMode(ThreadingMode.SHARED)
                .dirDeleteOnShutdown(true);

        ShutdownSignalBarrier barrier = new ShutdownSignalBarrier();
        try (MediaDriver driver = MediaDriver.launch(driverContext);
             Aeron aeron = Aeron.connect(new Aeron.Context().aeronDirectoryName(driver.aeronDirectoryName()));
             Subscription subscription = aeron.addSubscription(vendorChannel, vendorStreamId);
             Publication publication = aeron.addPublication(INTERNAL_CHANNEL, INTERNAL_STREAM_ID);
             AgentRunner runner = new AgentRunner(new BackoffIdleStrategy(), Throwable::printStackTrace, null,
                     new FeedHandlerAgent(feedId, subscription, publication, PairRegistry.DEFAULT,
                             LpRegistry.DEFAULT, SystemNanoClock.INSTANCE, counters));
             // Counters can be read from any thread, so reporting stays off the hot one.
             ScheduledExecutorService reporter = Executors.newSingleThreadScheduledExecutor()) {

            AgentRunner.startOnThread(runner);
            reporter.scheduleAtFixedRate(() -> System.out.println(counters), 1, 1, TimeUnit.SECONDS);
            System.out.printf("Feed handler %d: %s stream %d -> %s stream %d%n",
                    feedId, vendorChannel, vendorStreamId, INTERNAL_CHANNEL, INTERNAL_STREAM_ID);
            barrier.await();
            reporter.shutdownNow();
            System.out.println(counters);
        }
    }
}
