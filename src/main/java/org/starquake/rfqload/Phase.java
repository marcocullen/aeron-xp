package org.starquake.rfqload;

/**
 * A stretch of load with a result of its own.
 *
 * @param requests     how many are due, spread at random over the time, as from clients who know nothing of each other
 * @param pauseNanos   quiet time before it, so that what an overloaded service still has to do is not counted here
 */
record Phase(String name, Focus focus, long requests, long durationNanos, long pauseNanos) {
    /** Who asks, and for what. */
    enum Focus {
        /** A few clients ask much more often than the rest, and busy pairs are asked for most. */
        NORMAL,
        /** Every client in turn, each as often as the others. */
        EVERY_CLIENT,
        ONE_PAIR,
        ONE_CLIENT
    }

    Phase {
        if (requests < 1 || durationNanos < 1) {
            throw new IllegalArgumentException("nothing to do: " + name);
        }
    }

    double perSecond() {
        return requests * 1e9 / durationNanos;
    }
}
