package org.starquake.codec;

import org.starquake.sbe.InstrumentType;

/**
 * A mutable, pre-allocated quote. One instance is created up front and overwritten for every message, so the steady
 * state allocates nothing. Only the first {@link #levelCount} entries of each array are meaningful.
 */
public final class LadderQuote {
    public static final int MAX_LEVELS = 10;

    public long quoteId;
    public long sourceTimeNanos;
    public int pairId;
    public int lpId;
    public InstrumentType instrumentType;

    public int levelCount;
    public final long[] volumes = new long[MAX_LEVELS];
    public final long[] bids = new long[MAX_LEVELS];
    public final long[] asks = new long[MAX_LEVELS];

    public void copyFrom(LadderQuote other) {
        quoteId = other.quoteId;
        sourceTimeNanos = other.sourceTimeNanos;
        pairId = other.pairId;
        lpId = other.lpId;
        instrumentType = other.instrumentType;
        levelCount = other.levelCount;
        System.arraycopy(other.volumes, 0, volumes, 0, levelCount);
        System.arraycopy(other.bids, 0, bids, 0, levelCount);
        System.arraycopy(other.asks, 0, asks, 0, levelCount);
    }
}
