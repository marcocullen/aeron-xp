package org.starquake.engine;

import org.agrona.concurrent.status.AtomicCounter;
import org.agrona.concurrent.status.CountersManager;

/**
 * What happened to the quotes that reached a pricing instance, and to the books built from them. Only the pricing thread
 * writes these, so it uses {@code incrementOrdered}, which costs no atomic read-modify-write. Any thread may read them.
 */
public final class PricingCounters {
    public final AtomicCounter received;

    // Every received quote is counted in exactly one of these.
    public final AtomicCounter malformed;
    public final AtomicCounter notOwned;
    public final AtomicCounter unknownLp;
    public final AtomicCounter notSpot;
    public final AtomicCounter badLevel;
    public final AtomicCounter notClean;
    public final AtomicCounter accepted;

    /** Accepted, but the pair was already waiting to be priced. */
    public final AtomicCounter conflated;
    /** Accepted with levels, but none big enough for our smallest band. */
    public final AtomicCounter tooSmall;
    /** Sources whose live price was removed because their next quote was rejected. */
    public final AtomicCounter withdrawn;

    public final AtomicCounter booksTaken;
    public final AtomicCounter booksRefused;

    public PricingCounters(CountersManager counters) {
        received = counters.newCounter("received");
        malformed = counters.newCounter("malformed");
        notOwned = counters.newCounter("notOwned");
        unknownLp = counters.newCounter("unknownLp");
        notSpot = counters.newCounter("notSpot");
        badLevel = counters.newCounter("badLevel");
        notClean = counters.newCounter("notClean");
        accepted = counters.newCounter("accepted");
        conflated = counters.newCounter("conflated");
        tooSmall = counters.newCounter("tooSmall");
        withdrawn = counters.newCounter("withdrawn");
        booksTaken = counters.newCounter("booksTaken");
        booksRefused = counters.newCounter("booksRefused");
    }

    @Override
    public String toString() {
        return "received=" + received.get() + " malformed=" + malformed.get()
                + " notOwned=" + notOwned.get() + " unknownLp=" + unknownLp.get()
                + " notSpot=" + notSpot.get() + " badLevel=" + badLevel.get()
                + " notClean=" + notClean.get() + " accepted=" + accepted.get()
                + " conflated=" + conflated.get() + " tooSmall=" + tooSmall.get()
                + " withdrawn=" + withdrawn.get() + " booksTaken=" + booksTaken.get()
                + " booksRefused=" + booksRefused.get();
    }
}
