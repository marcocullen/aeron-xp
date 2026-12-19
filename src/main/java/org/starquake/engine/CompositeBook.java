package org.starquake.engine;

/**
 * One price per side in each standard band for one pair, and the quote each came from. Mutable and pre-allocated. All arrays
 * have one entry per band, smallest first.
 *
 * <p>A band that no source can fill has {@link #NO_PRICE} on both sides. Its feed, LP and quote ids are then left over
 * from an earlier book and mean nothing, so check {@link #hasPrice} first.
 */
public final class CompositeBook {
    /** Never a real price: those are positive. */
    public static final long NO_PRICE = 0;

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
}
