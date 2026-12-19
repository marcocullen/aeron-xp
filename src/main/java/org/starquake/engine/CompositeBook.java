package org.starquake.engine;

/**
 * One price per side in each standard band for one pair, and the quote it came from, if it came from just one. Mutable and pre-allocated. All arrays
 * have one entry per band, smallest first.
 *
 * <p>A band that no source can fill has {@link #NO_PRICE} on both sides.
 */
public final class CompositeBook {
    /** Never a real price: those are positive. */
    public static final long NO_PRICE = 0;
    /**
     * In place of a feed, for a side with no price, or one blended from several sources. The LP and quote id then mean
     * nothing. A blended price is traced by aggregating the recorded quotes again, not by a list of names here.
     */
    public static final int NO_SOURCE = -1;

    public final int bandCount;
    public final long[] volumes;

    public int pairId;

    // A quote id is only unique within one session of its feed, so feed, LP and quote id together name the quote behind a price.
    public final long[] bids;
    public final int[] bidFeeds;
    public final int[] bidLpIds;
    public final long[] bidQuoteIds;

    public final long[] asks;
    public final int[] askFeeds;
    public final int[] askLpIds;
    public final long[] askQuoteIds;

    public CompositeBook(long... volumes) {
        this.volumes = volumes.clone();
        bandCount = volumes.length;
        bids = new long[bandCount];
        bidFeeds = new int[bandCount];
        bidLpIds = new int[bandCount];
        bidQuoteIds = new long[bandCount];
        asks = new long[bandCount];
        askFeeds = new int[bandCount];
        askLpIds = new int[bandCount];
        askQuoteIds = new long[bandCount];
    }

    /** Whether any source can fill this band. A ladder always has both sides, so a band has both prices or neither. */
    public boolean hasPrice(int band) {
        return bids[band] != NO_PRICE;
    }

    /**
     * Whether someone bids at least what someone else asks. It happens between sources: one is stale or wrong. Only
     * meaningful for a band with a price.
     */
    public boolean isCrossed(int band) {
        return bids[band] >= asks[band];
    }
}
