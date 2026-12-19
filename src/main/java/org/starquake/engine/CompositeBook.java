package org.starquake.engine;

import org.starquake.codec.LadderQuote;

/**
 * The best price per volume band for one pair across all feeds and LPs, and who gave it. Mutable and pre-allocated. Only the first
 * {@link #levelCount} entries of each array are meaningful, in ascending volume.
 */
public final class CompositeBook {
    public static final int MAX_LEVELS = LadderQuote.MAX_LEVELS;

    public int pairId;
    /** Of the latest quote that went into the book, as is {@link #quoteId}. */
    public long sourceTimeNanos;
    public long quoteId;

    public int levelCount;
    public final long[] volumes = new long[MAX_LEVELS];
    public final long[] bids = new long[MAX_LEVELS];
    public final int[] bidFeeds = new int[MAX_LEVELS];
    public final int[] bidLpIds = new int[MAX_LEVELS];
    public final long[] asks = new long[MAX_LEVELS];
    public final int[] askFeeds = new int[MAX_LEVELS];
    public final int[] askLpIds = new int[MAX_LEVELS];

    public void copyFrom(CompositeBook source) {
        pairId = source.pairId;
        sourceTimeNanos = source.sourceTimeNanos;
        quoteId = source.quoteId;

        // Read once: under the seqlock the source may change while we copy. An int cannot tear, and every value ever
        // written is within bounds, so the copy is safe even when its result is about to be thrown away.
        int count = source.levelCount;
        levelCount = count;
        System.arraycopy(source.volumes, 0, volumes, 0, count);
        System.arraycopy(source.bids, 0, bids, 0, count);
        System.arraycopy(source.bidFeeds, 0, bidFeeds, 0, count);
        System.arraycopy(source.bidLpIds, 0, bidLpIds, 0, count);
        System.arraycopy(source.asks, 0, asks, 0, count);
        System.arraycopy(source.askFeeds, 0, askFeeds, 0, count);
        System.arraycopy(source.askLpIds, 0, askLpIds, 0, count);
    }
}
