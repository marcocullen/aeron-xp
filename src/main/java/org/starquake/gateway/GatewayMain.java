package org.starquake.gateway;

import io.aeron.Aeron;
import io.aeron.driver.MediaDriver;
import org.agrona.concurrent.ShutdownSignalBarrier;
import org.agrona.concurrent.UnsafeBuffer;
import org.agrona.concurrent.status.CountersManager;
import org.agrona.concurrent.status.CountersReader;
import org.starquake.refdata.PairRegistry;
import org.starquake.rfq.AeronRfqClient;
import org.starquake.rfq.RfqChannels;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.ByteBuffer;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * Serves the page that asks for quotes, as its own process with its own Media Driver. The addresses are in docs/RFQ.md.
 *
 * <p>There is no login, and whoever can reach it may ask as any client. So on a shared machine or network only listen on
 * {@code 127.0.0.1}.
 */
public final class GatewayMain {
    private static final String USAGE = "usage: GatewayMain <requestChannels> <answerChannels> <configChannel>"
            + " <listenAddress> <httpPort> <staticDir>\n"
            + "With several instances, put a comma between their channels, and name both lists in the same order";
    private static final int MAX_COUNTERS = 64;

    private GatewayMain() {
    }

    public static void main(String[] args) throws IOException {
        if (args.length != 6) {
            System.err.println(USAGE);
            System.exit(1);
        }
        List<AeronRfqClient.Instance> instances;
        try {
            instances = instances(args[0], args[1]);
        } catch (IllegalArgumentException e) {
            System.err.println(e.getMessage() + "\n" + USAGE);
            System.exit(1);
            return;
        }
        InetSocketAddress address = new InetSocketAddress(args[3], Integer.parseInt(args[4]));
        Path staticDir = Path.of(args[5]);
        CountersManager counters = new CountersManager(
                new UnsafeBuffer(ByteBuffer.allocateDirect(MAX_COUNTERS * CountersReader.METADATA_LENGTH)),
                new UnsafeBuffer(ByteBuffer.allocateDirect(MAX_COUNTERS * CountersReader.COUNTER_LENGTH)));
        QuietIdleStrategy driverIdle = new QuietIdleStrategy();

        ShutdownSignalBarrier barrier = new ShutdownSignalBarrier();
        try (MediaDriver driver = MediaDriver.launch(RfqChannels.driverContext().sharedIdleStrategy(driverIdle));
             Aeron aeron = Aeron.connect(new Aeron.Context().aeronDirectoryName(driver.aeronDirectoryName()));
             Gateway gateway = new Gateway(aeron, instances, args[2], PairRegistry.DEFAULT, counters, driverIdle::wake,
                     address, staticDir)) {
            System.out.printf("RFQ page: http://%s:%d/rfq/, files from %s, asks %d instances%n", args[3],
                    gateway.httpPort(), staticDir, instances.size());
            barrier.await();
        }
    }

    static List<AeronRfqClient.Instance> instances(String requestChannels, String answerChannels) {
        String[] requests = requestChannels.split(",");
        String[] answers = answerChannels.split(",");
        if (requests.length != answers.length) {
            throw new IllegalArgumentException(requests.length + " request channels and " + answers.length
                    + " answer channels");
        }
        List<AeronRfqClient.Instance> instances = new ArrayList<>();
        for (int i = 0; i < requests.length; i++) {
            instances.add(new AeronRfqClient.Instance(requests[i], answers[i]));
        }
        return instances;
    }
}
