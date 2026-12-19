package org.starquake.web;

/**
 * The newest message for a page, and a way to wait for the next. A reader that is slow misses the ones in between
 * and goes on with the newest, so it holds up nobody and no queue builds up behind it.
 */
public final class LatestSnapshot {
    /** @param number counts up from 1 */
    public record Snapshot(long number, String json) {
    }

    private Snapshot latest = new Snapshot(0, "");

    public synchronized void publish(String json) {
        latest = new Snapshot(latest.number() + 1, json);
        notifyAll();
    }

    /** Waits until there is one newer than {@code number}. Pass 0 for whatever is there. */
    public synchronized Snapshot awaitAfter(long number) throws InterruptedException {
        while (latest.number() <= number) {
            wait();
        }
        return latest;
    }
}
