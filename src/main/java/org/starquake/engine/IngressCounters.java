package org.starquake.engine;

import org.agrona.concurrent.status.AtomicCounter;
import org.agrona.concurrent.status.CountersManager;

/** What happened to the quotes that reached a pricing instance. */
public final class IngressCounters {
    public final AtomicCounter received;
    public final AtomicCounter malformed;
    public final AtomicCounter notOwned;
    public final AtomicCounter dirty;
    public final AtomicCounter bookUpdates;
    public final AtomicCounter published;
    public final AtomicCounter conflated;
    /** Counted by whoever reads the book store. */
    public final AtomicCounter readRetries;

    public IngressCounters(CountersManager counters) {
        received = counters.newCounter("received");
        malformed = counters.newCounter("malformed");
        notOwned = counters.newCounter("notOwned");
        dirty = counters.newCounter("dirty");
        bookUpdates = counters.newCounter("bookUpdates");
        published = counters.newCounter("published");
        conflated = counters.newCounter("conflated");
        readRetries = counters.newCounter("readRetries");
    }

    @Override
    public String toString() {
        return "received=" + received.get() + " malformed=" + malformed.get()
                + " notOwned=" + notOwned.get() + " dirty=" + dirty.get()
                + " bookUpdates=" + bookUpdates.get() + " published=" + published.get()
                + " conflated=" + conflated.get() + " readRetries=" + readRetries.get();
    }
}
