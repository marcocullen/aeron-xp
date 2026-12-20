package org.starquake.control;

/**
 * Spreads messages evenly: one in each interval. A thread that wakes up late may catch up, but only so far. After a
 * long pause it goes on from now, instead of sending all it has missed in one go.
 */
final class Pace {
    private final long intervalNanos;
    private final long mostBehindNanos;
    private long nextNanos;

    /** @param mostAtOnce after a pause */
    Pace(long intervalNanos, int mostAtOnce, long now) {
        this.intervalNanos = intervalNanos;
        mostBehindNanos = intervalNanos * (mostAtOnce - 1);
        nextNanos = now;
    }

    boolean isDue(long now) {
        if (now - nextNanos > mostBehindNanos) {
            nextNanos = now - mostBehindNanos;
        }
        return now - nextNanos >= 0;
    }

    /** Call it for each message that {@link #isDue} let go. */
    void sent() {
        nextNanos += intervalNanos;
    }
}
