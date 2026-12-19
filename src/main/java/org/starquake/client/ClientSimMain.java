package org.starquake.client;

import io.aeron.Aeron;
import io.aeron.CommonContext;
import io.aeron.driver.MediaDriver;
import io.aeron.driver.ThreadingMode;
import org.agrona.concurrent.AgentRunner;
import org.agrona.concurrent.BackoffIdleStrategy;
import org.agrona.concurrent.ShutdownSignalBarrier;
import org.agrona.concurrent.SystemNanoClock;
import org.starquake.refdata.ClientTier;
import org.starquake.refdata.PairRegistry;
import org.starquake.runtime.Channels;

import java.util.Arrays;
import java.util.List;

/**
 * A stand-in for our clients, as its own process with its own Media Driver. It only watches our quotes. One process
 * plays a client of every tier, or of those it is told to.
 */
public final class ClientSimMain {
    private static final int SHOWN_PAIR_ID = 1;

    private ClientSimMain() {
    }

    public static void main(String[] args) {
        if (args.length < 1 || args.length > 2) {
            System.err.println("usage: ClientSimMain <clientChannel> [tierIds]\n"
                    + "tierIds is a list such as 1,4. Without it, all four: 1,2,3,4");
            System.exit(1);
        }
        String clientChannel = args[0];
        List<ClientTier> tiers = parseTiers(args.length > 1 ? args[1] : "1,2,3,4");

        MediaDriver.Context driverContext = new MediaDriver.Context()
                .aeronDirectoryName(CommonContext.generateRandomDirName())
                .threadingMode(ThreadingMode.SHARED)
                .dirDeleteOnShutdown(true);

        ShutdownSignalBarrier barrier = new ShutdownSignalBarrier();
        try (MediaDriver driver = MediaDriver.launch(driverContext);
             Aeron aeron = Aeron.connect(new Aeron.Context().aeronDirectoryName(driver.aeronDirectoryName()));
             AgentRunner runner = new AgentRunner(new BackoffIdleStrategy(), Throwable::printStackTrace, null,
                     new ClientSimAgent(subscribe(aeron, clientChannel, tiers), SHOWN_PAIR_ID,
                             PairRegistry.DEFAULT.symbol(SHOWN_PAIR_ID), SystemNanoClock.INSTANCE,
                             System.out::println))) {

            AgentRunner.startOnThread(runner);
            System.out.printf("Client sim: %s, tiers %s%n", clientChannel, tiers);
            barrier.await();
        }
    }

    static List<ClientTier> parseTiers(String ids) {
        return Arrays.stream(ids.split(",")).map(id -> {
            int tierId = Integer.parseInt(id.trim());
            if (!ClientTier.isKnown(tierId) || tierId == ClientTier.HOUSE.id) {
                throw new IllegalArgumentException("not a client tier: " + tierId);
            }
            return ClientTier.of(tierId);
        }).distinct().toList();
    }

    /** Closed with the Aeron client. */
    private static List<ClientSimAgent.Feed> subscribe(Aeron aeron, String clientChannel, List<ClientTier> tiers) {
        String channel = Channels.onOneSocket(aeron, clientChannel);
        return tiers.stream()
                .map(tier -> new ClientSimAgent.Feed(tier, aeron.addSubscription(channel, tier.streamId)))
                .toList();
    }
}
