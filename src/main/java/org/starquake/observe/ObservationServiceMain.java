package org.starquake.observe;

import io.aeron.Aeron;
import io.aeron.CommonContext;
import io.aeron.driver.MediaDriver;
import io.aeron.driver.ThreadingMode;
import org.agrona.concurrent.ShutdownSignalBarrier;

import java.io.IOException;
import java.nio.file.Path;

/**
 * The observation service as its own process, with its own Media Driver. The processes it observes do not need it: it can
 * be stopped and started at any time. The channel is this host's own address, where the processes send their reports.
 */
public final class ObservationServiceMain {
    private ObservationServiceMain() {
    }

    public static void main(String[] args) throws IOException {
        if (args.length != 3) {
            System.err.println("usage: ObservationServiceMain <observationChannel> <httpPort> <staticDir>");
            System.exit(1);
        }
        String channel = args[0];
        int httpPort = Integer.parseInt(args[1]);
        Path staticDir = Path.of(args[2]);

        MediaDriver.Context driverContext = new MediaDriver.Context()
                .aeronDirectoryName(CommonContext.generateRandomDirName())
                .threadingMode(ThreadingMode.SHARED)
                .dirDeleteOnShutdown(true);

        ShutdownSignalBarrier barrier = new ShutdownSignalBarrier();
        try (MediaDriver driver = MediaDriver.launch(driverContext);
             Aeron aeron = Aeron.connect(new Aeron.Context().aeronDirectoryName(driver.aeronDirectoryName()));
             ObservationService service = new ObservationService(aeron, channel, httpPort, staticDir)) {
            System.out.printf("Observation: %s stream %d -> http://localhost:%d, files from %s%n",
                    channel, Observations.STREAM_ID, service.httpPort(), staticDir);
            barrier.await();
        }
    }
}
