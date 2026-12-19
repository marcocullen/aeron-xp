package org.starquake.codec;

import org.starquake.sbe.InstrumentType;

/**
 * A mutable, pre-allocated quote. One instance is created up front and overwritten for every message, so the steady
 * state allocates nothing. Only the first {@link #levelCount} entries of each array are meaningful.
 */
public final class LadderQuote {
    public static final int MAX_LEVELS = 10;

    /** Which feed handler sent it. */
    public int feedId;
    /** The vendor's session with that feed handler. */
    public int vendorSession;
    /** The vendor's own number, unique within one session. Out of order after a resend. */
    public long quoteId;
    /** Counts the messages the feed handler sent, so always in order. Set when sent. */
    public long streamSequence;

    /** The vendor's clock. */
    public long sourceTimeNanos;
    // The feed handler's monotonic clock. On another machine only the difference between the two means anything.
    public long receiveTimeNanos;
    public long sendTimeNanos;

    public int pairId;
    public int lpId;
    public InstrumentType instrumentType;

    public int levelCount;
    public final long[] volumes = new long[MAX_LEVELS];
    public final long[] bids = new long[MAX_LEVELS];
    public final long[] asks = new long[MAX_LEVELS];

    public void copyFrom(LadderQuote other) {
        feedId = other.feedId;
        vendorSession = other.vendorSession;
        quoteId = other.quoteId;
        streamSequence = other.streamSequence;
        sourceTimeNanos = other.sourceTimeNanos;
        receiveTimeNanos = other.receiveTimeNanos;
        sendTimeNanos = other.sendTimeNanos;
        pairId = other.pairId;
        lpId = other.lpId;
        instrumentType = other.instrumentType;
        levelCount = other.levelCount;
        System.arraycopy(other.volumes, 0, volumes, 0, levelCount);
        System.arraycopy(other.bids, 0, bids, 0, levelCount);
        System.arraycopy(other.asks, 0, asks, 0, levelCount);
    }
}
