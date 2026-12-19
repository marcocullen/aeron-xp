package org.starquake.control;

import io.aeron.Aeron;
import io.aeron.CommonContext;
import io.aeron.driver.MediaDriver;
import io.aeron.driver.ThreadingMode;
import org.agrona.concurrent.ShutdownSignalBarrier;
import org.agrona.concurrent.SystemEpochClock;
import org.starquake.refdata.PairRegistry;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.channels.FileChannel;
import java.nio.channels.OverlappingFileLockException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;

/**
 * The control service as its own process, with its own Media Driver. Pricing instances keep the last settings they
 * heard, so it can be stopped and started at any time. The addresses are in docs/CONTROL.md.
 *
 * <p>There is no login, so on a shared machine or network only listen on {@code 127.0.0.1}.
 */
public final class ControlMain {
    private ControlMain() {
    }

    public static void main(String[] args) throws IOException {
        if (args.length != 7) {
            System.err.println("usage: ControlMain <configChannel> <houseChannel> <clientChannel> <listenAddress>"
                    + " <httpPort> <staticDir> <stateDir>");
            System.exit(1);
        }
        String configChannel = args[0];
        String houseChannel = args[1];
        String clientChannel = args[2];
        InetSocketAddress address = new InetSocketAddress(args[3], Integer.parseInt(args[4]));
        Path staticDir = Path.of(args[5]);
        Path stateDir = Path.of(args[6]);

        PairRegistry pairs = PairRegistry.DEFAULT;
        MediaDriver.Context driverContext = new MediaDriver.Context()
                .aeronDirectoryName(CommonContext.generateRandomDirName())
                .threadingMode(ThreadingMode.SHARED)
                .dirDeleteOnShutdown(true);

        ShutdownSignalBarrier barrier = new ShutdownSignalBarrier();
        try (FileChannel lock = lock(stateDir)) {
            // Before anything is connected: without settings we can trust, nothing is sent to anyone.
            ConfigStore store = ConfigStore.open(stateDir, pairs, SystemEpochClock.INSTANCE);
            try (MediaDriver driver = MediaDriver.launch(driverContext);
                 Aeron aeron = Aeron.connect(new Aeron.Context().aeronDirectoryName(driver.aeronDirectoryName()));
                 ControlService service = new ControlService(aeron, configChannel, houseChannel, clientChannel, store,
                         pairs, address, staticDir)) {
                System.out.printf("Control: http://%s:%d/control/, files from %s, settings in %s, sent to %s%n",
                        args[3], service.httpPort(), staticDir, stateDir, configChannel);
                barrier.await();
            }
        }
    }

    /**
     * Two services with one state directory would overwrite each other's settings.
     *
     * @return what holds the lock until it is closed, or until the process ends, however it ends
     */
    static FileChannel lock(Path stateDir) throws IOException {
        Files.createDirectories(stateDir);
        FileChannel file = FileChannel.open(stateDir.resolve("lock"), StandardOpenOption.CREATE,
                StandardOpenOption.WRITE);
        try {
            if (file.tryLock() != null) {
                return file;
            }
        } catch (OverlappingFileLockException e) {
            // Held by this same process.
        }
        file.close();
        throw new IOException("Another control service is using " + stateDir);
    }
}
