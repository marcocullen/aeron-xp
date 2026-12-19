package org.starquake.runtime;

import io.aeron.Aeron;
import io.aeron.CommonContext;
import io.aeron.driver.MediaDriver;
import io.aeron.driver.ThreadingMode;
import org.agrona.concurrent.BackoffIdleStrategy;
import org.agrona.concurrent.BusySpinIdleStrategy;
import org.agrona.concurrent.IdleStrategy;

/**
 * How the processes on a price's path trade processor time for latency. Off by default, so that everything fits on a
 * laptop. With {@code LOW_LATENCY=1} in the environment no thread on the path ever sleeps: it takes two whole cores for
 * each process, one for the Media Driver and one for our own thread.
 *
 * <p>The driver keeps one shared thread. Aeron's own {@code low-latency.properties} gives it three, but then our three
 * processes spin on twelve cores, and on a machine without that many to spare the threads push each other off them.
 *
 * <p>{@code SPIN_AGENT=1} is the middle ground: only the agent thread of a process spins, and its Media Driver stays
 * shared, so the process takes one core instead of four. {@code LOW_LATENCY=1} subsumes it.
 *
 * <p>Aeron's bounds checks are read before any of our code runs, so whoever starts the JVM turns those off.
 */
public final class LowLatency {
    public static final boolean ON = "1".equals(System.getenv("LOW_LATENCY"));
    /** Spin the agent thread only, leaving the Media Driver shared. */
    public static final boolean AGENT_SPIN = "1".equals(System.getenv("SPIN_AGENT"));

    private static final int SOCKET_BUFFER_LENGTH = 2 * 1024 * 1024;

    private LowLatency() {
    }

    public static MediaDriver.Context driverContext() {
        return driverContext(ON);
    }

    static MediaDriver.Context driverContext(boolean lowLatency) {
        MediaDriver.Context context = new MediaDriver.Context()
                .aeronDirectoryName(CommonContext.generateRandomDirName())
                .dirDeleteOnShutdown(true)
                // One thread for the conductor, the sender and the receiver.
                .threadingMode(ThreadingMode.SHARED);
        if (!lowLatency) {
            return context;
        }
        return context.sharedIdleStrategy(BusySpinIdleStrategy.INSTANCE)
                // If the system allows less, the driver prints a warning and goes on. A burst may then overflow the
                // buffer, and Aeron has to send the lost part again.
                .socketSndbufLength(SOCKET_BUFFER_LENGTH)
                .socketRcvbufLength(SOCKET_BUFFER_LENGTH)
                .initialWindowLength(SOCKET_BUFFER_LENGTH)
                .termBufferSparseFile(false);
    }

    public static Aeron.Context aeronContext(MediaDriver driver) {
        return new Aeron.Context().aeronDirectoryName(driver.aeronDirectoryName()).preTouchMappedMemory(ON);
    }

    /** For the one thread in each process that a price goes through. */
    public static IdleStrategy criticalThreadIdleStrategy() {
        return criticalThreadIdleStrategy(ON || AGENT_SPIN);
    }

    static IdleStrategy criticalThreadIdleStrategy(boolean lowLatency) {
        return lowLatency ? BusySpinIdleStrategy.INSTANCE : new BackoffIdleStrategy();
    }
}
