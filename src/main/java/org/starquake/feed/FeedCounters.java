package org.starquake.feed;

import org.agrona.concurrent.status.AtomicCounter;
import org.agrona.concurrent.status.CountersManager;

/** One counter per thing that can happen to a vendor tick. */
public final class FeedCounters {
    public final AtomicCounter received;
    public final AtomicCounter published;
    public final AtomicCounter malformed;
    public final AtomicCounter unknownSymbol;
    public final AtomicCounter unknownLp;
    public final AtomicCounter badPrice;
    public final AtomicCounter tooManyBands;
    public final AtomicCounter ticksMissed;
    public final AtomicCounter sequenceResets;
    public final AtomicCounter notConnected;
    public final AtomicCounter backPressured;

    public FeedCounters(CountersManager counters) {
        received = counters.newCounter("received");
        published = counters.newCounter("published");
        malformed = counters.newCounter("malformed");
        unknownSymbol = counters.newCounter("unknownSymbol");
        unknownLp = counters.newCounter("unknownLp");
        badPrice = counters.newCounter("badPrice");
        tooManyBands = counters.newCounter("tooManyBands");
        ticksMissed = counters.newCounter("ticksMissed");
        sequenceResets = counters.newCounter("sequenceResets");
        notConnected = counters.newCounter("notConnected");
        backPressured = counters.newCounter("backPressured");
    }

    @Override
    public String toString() {
        return "received=" + received.get() + " published=" + published.get()
                + " malformed=" + malformed.get() + " unknownSymbol=" + unknownSymbol.get()
                + " unknownLp=" + unknownLp.get() + " badPrice=" + badPrice.get()
                + " tooManyBands=" + tooManyBands.get() + " ticksMissed=" + ticksMissed.get()
                + " sequenceResets=" + sequenceResets.get() + " notConnected=" + notConnected.get()
                + " backPressured=" + backPressured.get();
    }
}
