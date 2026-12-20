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

    /** One heard of for the first time, with all of its allowance. @param first copied */
    KnownClient(ClientRecord first, long now) {
        record.copyFrom(first);
        allowance = first.maxRequestsPerSecond * ONE_REQUEST;
        filledAt = now;
    }

    /**
     * Takes over a newer record. That gives the client nothing extra: until now the old rate counts, and the new one only
     * from here on.
     */
    void change(ClientRecord newer, long now) {
        fill(now);
        record.copyFrom(newer);
    }

    /** Takes one request from the allowance. @return false if there is none left, and then nothing is taken */
    boolean take(long now) {
        fill(now);
        if (allowance < ONE_REQUEST) {
            return false;
        }
        allowance -= ONE_REQUEST;
        return true;
    }

    /** Adds what has come back since the last time, at the rate of the record. If that was lowered, what is too much goes. */
    private void fill(long now) {
        long rate = record.maxRequestsPerSecond;
        // After a second it is full in any case, and a very long time would overflow.
        long elapsed = Math.min(now - filledAt, FILL_NANOS);
        allowance = Math.min(allowance + elapsed * rate, rate * ONE_REQUEST);
        filledAt = now;
    }
}
