package org.starquake.engine;

import org.agrona.concurrent.status.AtomicCounter;
import org.agrona.concurrent.status.CountersManager;

/** What happened to the quotes that reached a pricing instance. */
public final class IngressCounters {
    public final AtomicCounter received;
    public final AtomicCounter malformed;
    public final AtomicCounter notOwned;
    public final AtomicCounter unknownLp;
    public final AtomicCounter notSpot;
    public final AtomicCounter badLevel;
    public final AtomicCounter dirty;
    public final AtomicCounter bookUpdates;
    public final AtomicCounter published;
    public final AtomicCounter conflated;

    public IngressCounters(CountersManager counters) {
        received = counters.newCounter("received");
        malformed = counters.newCounter("malformed");
        notOwned = counters.newCounter("notOwned");
        unknownLp = counters.newCounter("unknownLp");
        notSpot = counters.newCounter("notSpot");
        badLevel = counters.newCounter("badLevel");
        dirty = counters.newCounter("dirty");
        bookUpdates = counters.newCounter("bookUpdates");
        published = counters.newCounter("published");
        conflated = counters.newCounter("conflated");
    }

    @Override
    public String toString() {
        return "received=" + received.get() + " malformed=" + malformed.get()
                + " notOwned=" + notOwned.get()
                + " unknownLp=" + unknownLp.get() + " notSpot=" + notSpot.get()
                + " badLevel=" + badLevel.get() + " dirty=" + dirty.get()
                + " bookUpdates=" + bookUpdates.get() + " published=" + published.get()
                + " conflated=" + conflated.get();
    }
}
