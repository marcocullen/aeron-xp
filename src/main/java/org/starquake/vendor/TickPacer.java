package org.starquake.vendor;

import java.util.SplittableRandom;
import java.util.concurrent.TimeUnit;

/**
 * When ticks are due. Time is cut into cycles of 20 ms. Somewhere in each is a burst of 1 to 4 ms at four times the
 * average rate, and the rest is slowed down by as much as the burst ran ahead. So every cycle ends exactly on the
 * average.
 */
final class TickPacer {
    static final long CYCLE_NANOS = TimeUnit.MILLISECONDS.toNanos(20);
    static final int BURST_FACTOR = 4;
    private static final long MIN_BURST_NANOS = TimeUnit.MILLISECONDS.toNanos(1);
    private static final long MAX_BURST_NANOS = TimeUnit.MILLISECONDS.toNanos(4);
    /** Time is counted in nanoseconds x ticks per second, so this much is worth a tick, and nothing is rounded away. */
    private static final long CREDIT_PER_TICK = TimeUnit.SECONDS.toNanos(1);

    private final SplittableRandom random;
    private final long ticksPerSecond;

    private long cycleStart;
    private long burstStart;
    private long burstLength;
    /** How far into the cycle we are, as the traffic sees it: faster than the clock in a burst, slower outside it. */
    private long progress;
    private long credit;

    TickPacer(SplittableRandom random, long ticksPerSecond) {
        if (ticksPerSecond < 1) {
            throw new IllegalArgumentException("ticks per second must be at least 1: " + ticksPerSecond);
        }
        this.random = random;
        this.ticksPerSecond = ticksPerSecond;
        placeBurst();
    }

    /** @param nanos time since the start. The work is in proportion to the time since the last call */
    void advanceTo(long nanos) {
        while (nanos - cycleStart >= CYCLE_NANOS) {
            earn(CYCLE_NANOS);
            cycleStart += CYCLE_NANOS;
            progress = 0;
            placeBurst();
        }
        earn(progressAt(nanos - cycleStart));
    }

    /** @return whether a tick was due. If so it now counts as sent */
    boolean take() {
        if (credit < CREDIT_PER_TICK) {
            return false;
        }
        credit -= CREDIT_PER_TICK;
        return true;
    }

    private void earn(long newProgress) {
        // If the thread cannot keep up at all, at most a second's worth of ticks is owed.
        credit = Math.min(credit + (newProgress - progress) * ticksPerSecond, ticksPerSecond * CREDIT_PER_TICK);
        progress = newProgress;
    }

    private long progressAt(long sinceCycleStart) {
        long inBurst = Math.clamp(sinceCycleStart - burstStart, 0, burstLength);
        long outside = sinceCycleStart - inBurst;
        return BURST_FACTOR * inBurst
                + outside * (CYCLE_NANOS - BURST_FACTOR * burstLength) / (CYCLE_NANOS - burstLength);
    }

    private void placeBurst() {
        burstLength = random.nextLong(MIN_BURST_NANOS, MAX_BURST_NANOS + 1);
        burstStart = random.nextLong(CYCLE_NANOS - burstLength + 1);
    }
}
