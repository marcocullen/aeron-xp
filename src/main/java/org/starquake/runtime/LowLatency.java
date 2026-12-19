package org.starquake.runtime;

import io.aeron.Aeron;
import io.aeron.CommonContext;
import io.aeron.driver.MediaDriver;
import io.aeron.driver.ThreadingMode;
import org.agrona.concurrent.BackoffIdleStrategy;
import org.agrona.concurrent.BusySpinIdleStrategy;
import org.agrona.concurrent.IdleStrategy;
import org.agrona.concurrent.NoOpIdleStrategy;

/**
 * How the processes on a price's path trade processor time for latency. Off by default, so that everything fits on a
 * laptop. With {@code LOW_LATENCY=1} in the environment no thread on the path ever sleeps: it takes four whole cores for
 * each process, three for the Media Driver and one for our own thread. The settings are those of Aeron's own
 * {@code low-latency.properties}.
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
                .dirDeleteOnShutdown(true);
        if (!lowLatency) {
            return context.threadingMode(ThreadingMode.SHARED);
        }
        return context.threadingMode(ThreadingMode.DEDICATED)
                // The sender and receiver poll a socket each time round, which is pause enough.
                .senderIdleStrategy(NoOpIdleStrategy.INSTANCE)
                .receiverIdleStrategy(NoOpIdleStrategy.INSTANCE)
                .conductorIdleStrategy(BusySpinIdleStrategy.INSTANCE)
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
