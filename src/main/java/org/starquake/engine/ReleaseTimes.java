package org.starquake.engine;

/**
 * Per slot, the next time one of its tiers may need a price even if no quote arrives. There are a few dozen slots, so
 * finding the one that is due is a walk over a short array: simpler than a timer wheel, and no slower at this size.
 *
 * <p>Not thread safe. Times are from a monotonic clock, so they are subtracted, and the difference compared.
 */
final class ReleaseTimes {
    static final int NONE = -1;

    private final boolean[] scheduled;
    private final long[] times;

    ReleaseTimes(int slotCount) {
        scheduled = new boolean[slotCount];
        times = new long[slotCount];
    }

    /** Replaces the slot's time. */
    void schedule(int slot, long time) {
        scheduled[slot] = true;
        times[slot] = time;
    }

    /** Moves the slot's time forward, unless it is earlier already. */
    void scheduleBy(int slot, long time) {
        if (!scheduled[slot] || time - times[slot] < 0) {
            schedule(slot, time);
        }
    }

    void cancel(int slot) {
        scheduled[slot] = false;
    }

    boolean isDue(int slot, long now) {
        return scheduled[slot] && now - times[slot] >= 0;
    }

    /** Only meaningful while the slot {@link #isDue}. */
    long time(int slot) {
        return times[slot];
    }

    /** The slot whose time passed longest ago, or {@link #NONE}. */
    int mostOverdue(long now) {
        int most = NONE;
        long longest = -1;
        for (int slot = 0; slot < times.length; slot++) {
            long overdue = now - times[slot];
            if (overdue > longest && scheduled[slot]) {
                most = slot;
                longest = overdue;
            }
        }
        return most;
    }
}
