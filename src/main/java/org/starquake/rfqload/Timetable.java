package org.starquake.rfqload;

import java.util.SplittableRandom;

/**
 * When requests are due. A given number of them is spread at random over a given time, as if each had picked its moment
 * without knowing of the others. So now and then several come close together, as they do from real clients. It is fixed
 * by the seed, and nothing that happens to the requests changes it.
 */
final class Timetable {
    private final SplittableRandom random;
    private long end;
    private long left;
    private long due;

    Timetable(SplittableRandom random) {
        this.random = random;
    }

    void start(long now, long requests, long durationNanos) {
        due = now;
        end = now + durationNanos;
        left = requests;
        if (left > 0) {
            toNext();
        }
    }

    /** Whether there is one more. */
    boolean hasNext() {
        return left > 0;
    }

    /** When it is due. Only if there is one. */
    long nextDue() {
        return due;
    }

    /** Takes the one that {@link #nextDue} spoke of. */
    void take() {
        left--;
        if (left > 0) {
            toNext();
        }
    }

    private void toNext() {
        // The earliest of n moments, picked evenly from the time that is left.
        double share = 1 - Math.pow(1 - random.nextDouble(), 1.0 / left);
        due += (long) (share * (end - due));
    }
}
