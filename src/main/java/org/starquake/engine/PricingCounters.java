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
    public final AtomicCounter accepted;

    /** Accepted, but the pair was already waiting to be priced. */
    public final AtomicCounter conflated;
    /** Accepted with levels, but none big enough for our smallest band. */
    public final AtomicCounter tooSmall;
    /** Live prices removed, by a quote with no levels or by one we rejected. */
    public final AtomicCounter withdrawn;

    /** Books whose client quote was sent. */
    public final AtomicCounter booksTaken;
    /** Books whose client quote was not, so the pair was priced again later. Counts every attempt. */
    public final AtomicCounter booksRefused;

    // Why a client quote was refused.
    public final AtomicCounter clientNotConnected;
    public final AtomicCounter clientBackPressured;

    // Bands of the books taken that were no good to a client. Refused attempts are not counted: with no client there are
    // thousands a second.
    public final AtomicCounter bandsMissing;
    public final AtomicCounter bandsCrossed;
    /** Client quotes sent with no band at all, which tell the client to stop. */
    public final AtomicCounter emptyQuotes;

    public PricingCounters(CountersManager counters) {
        received = counters.newCounter("received");
        malformed = counters.newCounter("malformed");
        notOwned = counters.newCounter("notOwned");
        unknownLp = counters.newCounter("unknownLp");
        notSpot = counters.newCounter("notSpot");
        badLevel = counters.newCounter("badLevel");
        accepted = counters.newCounter("accepted");
        conflated = counters.newCounter("conflated");
        tooSmall = counters.newCounter("tooSmall");
        withdrawn = counters.newCounter("withdrawn");
        booksTaken = counters.newCounter("booksTaken");
        booksRefused = counters.newCounter("booksRefused");
        clientNotConnected = counters.newCounter("clientNotConnected");
        clientBackPressured = counters.newCounter("clientBackPressured");
        bandsMissing = counters.newCounter("bandsMissing");
        bandsCrossed = counters.newCounter("bandsCrossed");
        emptyQuotes = counters.newCounter("emptyQuotes");
    }

    @Override
    public String toString() {
        return "received=" + received.get() + " malformed=" + malformed.get()
                + " notOwned=" + notOwned.get() + " unknownLp=" + unknownLp.get()
                + " notSpot=" + notSpot.get() + " badLevel=" + badLevel.get()
                + " accepted=" + accepted.get()
                + " conflated=" + conflated.get() + " tooSmall=" + tooSmall.get()
                + " withdrawn=" + withdrawn.get() + " booksTaken=" + booksTaken.get()
                + " booksRefused=" + booksRefused.get()
                + " clientNotConnected=" + clientNotConnected.get()
                + " clientBackPressured=" + clientBackPressured.get()
                + " bandsMissing=" + bandsMissing.get() + " bandsCrossed=" + bandsCrossed.get()
                + " emptyQuotes=" + emptyQuotes.get();
    }
}
