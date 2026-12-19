package org.starquake.feed;

import org.agrona.concurrent.status.AtomicCounter;
import org.agrona.concurrent.status.CountersManager;

/**
 * One counter per thing that can happen to a vendor tick. Only the feed handler's thread writes these, so it uses
 * {@code incrementOrdered}, which costs no atomic read-modify-write. Any thread may read them.
 */
public final class FeedCounters {
    public final AtomicCounter received;
    /** Good quotes sent, including those that had to wait. */
    public final AtomicCounter published;
    /** Withdrawals sent: the vendor's own, and ours for a tick we could not use. */
    public final AtomicCounter withdrawalsPublished;
    public final AtomicCounter malformed;
    public final AtomicCounter unknownSymbol;
    public final AtomicCounter unknownLp;
    public final AtomicCounter priceOutOfRange;
    public final AtomicCounter tooManyBands;

    // Turned away by the cleanser.
    public final AtomicCounter badSize;
    public final AtomicCounter badPrice;
    public final AtomicCounter crossed;
    public final AtomicCounter spike;

    public final AtomicCounter ticksMissed;
    public final AtomicCounter sequenceResets;

    // Quotes and withdrawals that could not be sent at once. They wait, and only the latest per source is kept.
    public final AtomicCounter notConnected;
    public final AtomicCounter backPressured;

    public FeedCounters(CountersManager counters) {
        received = counters.newCounter("received");
        published = counters.newCounter("published");
        withdrawalsPublished = counters.newCounter("withdrawalsPublished");
        malformed = counters.newCounter("malformed");
        unknownSymbol = counters.newCounter("unknownSymbol");
        unknownLp = counters.newCounter("unknownLp");
        priceOutOfRange = counters.newCounter("priceOutOfRange");
        tooManyBands = counters.newCounter("tooManyBands");
        badSize = counters.newCounter("badSize");
        badPrice = counters.newCounter("badPrice");
        crossed = counters.newCounter("crossed");
        spike = counters.newCounter("spike");
        ticksMissed = counters.newCounter("ticksMissed");
        sequenceResets = counters.newCounter("sequenceResets");
        notConnected = counters.newCounter("notConnected");
        backPressured = counters.newCounter("backPressured");
    }

    @Override
    public String toString() {
        return "received=" + received.get() + " published=" + published.get()
                + " withdrawalsPublished=" + withdrawalsPublished.get()
                + " malformed=" + malformed.get() + " unknownSymbol=" + unknownSymbol.get()
                + " unknownLp=" + unknownLp.get() + " priceOutOfRange=" + priceOutOfRange.get()
                + " tooManyBands=" + tooManyBands.get() + " badSize=" + badSize.get()
                + " badPrice=" + badPrice.get() + " crossed=" + crossed.get() + " spike=" + spike.get()
                + " ticksMissed=" + ticksMissed.get() + " sequenceResets=" + sequenceResets.get()
                + " notConnected=" + notConnected.get() + " backPressured=" + backPressured.get();
    }
}
