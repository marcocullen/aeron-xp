package org.starquake.rfq;

import org.starquake.config.ClientRecord;

import java.util.concurrent.TimeUnit;

/**
 * One client as the service thread has it: its record, and what is left of its allowance of requests. The allowance is
 * the client's, so all sessions that ask for it draw on the same one.
 */
final class KnownClient {
    /** What one request takes. A rate times nanoseconds is then what comes back, so nothing is rounded. */
    private static final long ONE_REQUEST = TimeUnit.SECONDS.toNanos(1);
    private static final long FILL_NANOS = TimeUnit.SECONDS.toNanos(1);

    final ClientRecord record = new ClientRecord();
    /** At most 10,000 requests, 1e13 in this unit, so no sum here comes near the end of a {@code long}. */
    private long allowance;
    private long filledAt;

    /** For a client heard of for the first time. A change of its record gives it nothing extra. */
    void fill(long now) {
        allowance = record.maxRequestsPerSecond * ONE_REQUEST;
        filledAt = now;
    }

    /** Takes one request from the allowance. @return false if there is none left, and then nothing is taken */
    boolean take(long now) {
        long rate = record.maxRequestsPerSecond;
        long elapsed = Math.min(now - filledAt, FILL_NANOS);
        // Also down, if the desk has lowered the rate.
        allowance = Math.min(allowance + elapsed * rate, rate * ONE_REQUEST);
        filledAt = now;
        if (allowance < ONE_REQUEST) {
            return false;
        }
        allowance -= ONE_REQUEST;
        return true;
    }
}
