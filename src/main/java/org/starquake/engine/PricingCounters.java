package org.starquake.engine;

import org.agrona.concurrent.status.AtomicCounter;
import org.agrona.concurrent.status.CountersManager;
import org.starquake.refdata.ClientTier;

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

    /** Times a pair was priced while quotes may still have been waiting, because the engine had read enough for one go. */
    public final AtomicCounter readBoundReached;

    /** Client quotes sent, to all tiers together. */
    public final AtomicCounter booksTaken;
    /** Client quotes refused, for all tiers together. Counts every attempt. */
    public final AtomicCounter booksRefused;

    // Why a client quote was refused.
    public final AtomicCounter clientNotConnected;
    public final AtomicCounter clientBackPressured;

    // Bands that were no good to any client, once per book, however many tiers it was priced for. Only for a book that
    // at least one tier was sent: with no client there are thousands a second.
    public final AtomicCounter bandsMissing;
    public final AtomicCounter bandsCrossed;
    /** Client quotes sent with no band at all, which tell the client to stop. */
    public final AtomicCounter emptyQuotes;

    // By tier id.
    public final AtomicCounter[] sent = new AtomicCounter[ClientTier.COUNT];
    /** A changed book that was not sent, because the tier's interval was not over. */
    public final AtomicCounter[] held = new AtomicCounter[ClientTier.COUNT];
    /** Sent before the interval was over, because the mid had moved far enough. Also counted as sent. */
    public final AtomicCounter[] breakouts = new AtomicCounter[ClientTier.COUNT];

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
        readBoundReached = counters.newCounter("readBoundReached");
        booksTaken = counters.newCounter("booksTaken");
        booksRefused = counters.newCounter("booksRefused");
        clientNotConnected = counters.newCounter("clientNotConnected");
        clientBackPressured = counters.newCounter("clientBackPressured");
        bandsMissing = counters.newCounter("bandsMissing");
        bandsCrossed = counters.newCounter("bandsCrossed");
        emptyQuotes = counters.newCounter("emptyQuotes");
        for (ClientTier tier : ClientTier.values()) {
            sent[tier.id] = counters.newCounter("sent" + tier.label);
            held[tier.id] = counters.newCounter("held" + tier.label);
            breakouts[tier.id] = counters.newCounter("breakouts" + tier.label);
        }
    }

    @Override
    public String toString() {
        StringBuilder text = new StringBuilder("received=" + received.get() + " malformed=" + malformed.get()
                + " notOwned=" + notOwned.get() + " unknownLp=" + unknownLp.get()
                + " notSpot=" + notSpot.get() + " badLevel=" + badLevel.get()
                + " accepted=" + accepted.get()
                + " conflated=" + conflated.get() + " tooSmall=" + tooSmall.get()
                + " withdrawn=" + withdrawn.get()
                + " readBoundReached=" + readBoundReached.get() + " booksTaken=" + booksTaken.get()
                + " booksRefused=" + booksRefused.get()
                + " clientNotConnected=" + clientNotConnected.get()
                + " clientBackPressured=" + clientBackPressured.get()
                + " bandsMissing=" + bandsMissing.get() + " bandsCrossed=" + bandsCrossed.get()
                + " emptyQuotes=" + emptyQuotes.get());
        for (ClientTier tier : ClientTier.values()) {
            text.append(" | ").append(tier.label)
                    .append(" sent=").append(sent[tier.id].get())
                    .append(" held=").append(held[tier.id].get())
                    .append(" breakouts=").append(breakouts[tier.id].get());
        }
        return text.toString();
    }
}
