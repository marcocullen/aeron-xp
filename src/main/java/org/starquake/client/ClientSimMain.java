package org.starquake.client;

import io.aeron.Aeron;
import io.aeron.CommonContext;
import io.aeron.Subscription;
import io.aeron.driver.MediaDriver;
import io.aeron.driver.ThreadingMode;
import org.agrona.concurrent.AgentRunner;
import org.agrona.concurrent.BackoffIdleStrategy;
import org.agrona.concurrent.ShutdownSignalBarrier;
import org.agrona.concurrent.SystemNanoClock;
import org.starquake.engine.PricingMain;

/** A stand-in for a client, as its own process with its own Media Driver. It only watches our quotes. */
public final class ClientSimMain {
    private ClientSimMain() {
    }

    public static void main(String[] args) {
        if (args.length != 1) {
            System.err.println("usage: ClientSimMain <clientChannel>");
            System.exit(1);
        }
        String clientChannel = args[0];

        MediaDriver.Context driverContext = new MediaDriver.Context()
                .aeronDirectoryName(CommonContext.generateRandomDirName())
                .threadingMode(ThreadingMode.SHARED)
                .dirDeleteOnShutdown(true);

        ShutdownSignalBarrier barrier = new ShutdownSignalBarrier();
        try (MediaDriver driver = MediaDriver.launch(driverContext);
             Aeron aeron = Aeron.connect(new Aeron.Context().aeronDirectoryName(driver.aeronDirectoryName()));
             Subscription subscription = aeron.addSubscription(clientChannel, PricingMain.CLIENT_STREAM_ID);
             AgentRunner runner = new AgentRunner(new BackoffIdleStrategy(), Throwable::printStackTrace, null,
                     new ClientSimAgent(subscription, SystemNanoClock.INSTANCE))) {

            AgentRunner.startOnThread(runner);
            System.out.printf("Client sim: %s stream %d%n", clientChannel, PricingMain.CLIENT_STREAM_ID);
            barrier.await();
        }
    }
}
