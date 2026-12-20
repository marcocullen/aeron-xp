package org.starquake.gateway;

import org.agrona.concurrent.IdleStrategy;
import org.starquake.rfq.RfqChannels;

import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;

/**
 * While somebody asks it is {@link RfqChannels#idleStrategy}, which looks for work some 10,000 times a second so that a round
 * trip is fast. A page is mostly looked at, not used. So a second after the last request it sleeps for longer, until
 * {@link #wake}. One for each thread.
 */
final class QuietIdleStrategy implements IdleStrategy {
    /** Longer than a request can take, so that nobody's answer waits for a sleeper. */
    private static final long AWAKE_NANOS = TimeUnit.SECONDS.toNanos(1);
    /** Clients keep coming in, 1,000 a second, so not for too long. */
    private static final long SLEEP_NANOS = TimeUnit.MILLISECONDS.toNanos(5);

    private final IdleStrategy awake = RfqChannels.idleStrategy();
    private volatile long awakeUntil = System.nanoTime();
    private volatile Thread sleeper;

    /** From any thread, after there is something to do. */
    void wake() {
        awakeUntil = System.nanoTime() + AWAKE_NANOS;
        // If it was just about to sleep, it does not.
        LockSupport.unpark(sleeper);
    }

    @Override
    public void idle(int workCount) {
        if (System.nanoTime() - awakeUntil < 0) {
            awake.idle(workCount);
        } else if (workCount == 0) {
            sleep();
        }
    }

    @Override
    public void idle() {
        idle(0);
    }

    private void sleep() {
        if (sleeper == null) {
            sleeper = Thread.currentThread();
        }
        LockSupport.parkNanos(this, SLEEP_NANOS);
    }

    @Override
    public void reset() {
        awake.reset();
    }
}
