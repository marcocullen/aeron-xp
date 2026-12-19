package org.starquake.engine;

import org.starquake.codec.LadderQuote;

import java.util.Arrays;

/**
 * Keeps the latest prices of each source per pair and combines them on demand. A source is one LP on one feed: the same
 * LP reached through two vendors quotes two separate prices.
 *
 * <p>The two halves cost very different amounts, so they are separate calls. {@link #update} runs for every quote and
 * touches one source. {@link #build} reads every source, and runs only when the pair is about to be priced.
 *
 * <p>Prices are kept per standard band, not per band the LP sent. Bands are full amount: a source's price for size V is
 * that of its smallest band of at least V, and bands are never added together.
 *
 * <p>Not thread safe. Allocates nothing after construction.
 */
public final class CompositeBuilder {
    // Chosen so that a source with no price loses every comparison, and build needs no check for it.
    private static final long NO_BID = 0;
    private static final long NO_ASK = Long.MAX_VALUE;

    private final long[] bands;
    private final int idsPerFeed;
    private final int sourceCount;

    // One array per slot, holding every band of source 0, then of source 1, and so on, so build reads memory in order.
    private final long[][] bids;
    private final long[][] asks;
    // Indexed by slot, then source.
    private final long[][] quoteIds;

    // Which source is winning each band while a book is being built.
    private final int[] bidSources;
    private final int[] askSources;

    /**
     * @param maxLpId the caller must reject any quote with a higher LP id: it would land on another feed's source
     * @param bands   the sizes we price, ascending
     */
    public CompositeBuilder(int slotCount, int feedCount, int maxLpId, long... bands) {
        checkBands(bands);
        this.bands = bands.clone();
        idsPerFeed = maxLpId + 1;
        sourceCount = feedCount * idsPerFeed;
        bids = new long[slotCount][sourceCount * bands.length];
        asks = new long[slotCount][sourceCount * bands.length];
        quoteIds = new long[slotCount][sourceCount];
        for (long[] slotAsks : asks) {
            Arrays.fill(slotAsks, NO_ASK);
        }
        bidSources = new int[bands.length];
        askSources = new int[bands.length];
    }

    private static void checkBands(long[] bands) {
        if (bands.length == 0) {
            throw new IllegalArgumentException("at least one band is needed");
        }
        long previous = 0;
        for (long band : bands) {
            if (band <= previous) {
                throw new IllegalArgumentException("bands must be positive and ascending: " + Arrays.toString(bands));
            }
            previous = band;
        }
    }

    /** A book of the right shape to pass to {@link #build}. */
    public CompositeBook newBook() {
        return new CompositeBook(bands);
    }

    /**
     * Replaces everything this source had for the pair. A quote with no levels withdraws it.
     *
     * @return false if the source now prices no band at all, because the quote was empty or too small for every band
     */
    public boolean update(int slot, int feed, LadderQuote quote) {
        int source = source(feed, quote.lpId);
        long[] slotBids = bids[slot];
        long[] slotAsks = asks[slot];
        int at = source * bands.length;
        boolean priced = false;
        for (long band : bands) {
            int level = levelFor(quote, band);
            if (level < 0) {
                slotBids[at] = NO_BID;
                slotAsks[at] = NO_ASK;
            } else {
                slotBids[at] = quote.bids[level];
                slotAsks[at] = quote.asks[level];
                priced = true;
            }
            at++;
        }
        quoteIds[slot][source] = quote.quoteId;
        return priced;
    }

    /**
     * Removes this source's prices for the pair.
     *
     * @return true if it had any, so the composite may have changed
     */
    public boolean withdraw(int slot, int feed, int lpId) {
        int from = source(feed, lpId) * bands.length;
        boolean hadPrice = false;
        for (int at = from; at < from + bands.length; at++) {
            hadPrice |= bids[slot][at] != NO_BID;
            bids[slot][at] = NO_BID;
            asks[slot][at] = NO_ASK;
        }
        return hadPrice;
    }

    /** Combines every source's latest prices for the pair into {@code into}, which came from {@link #newBook}. */
    public void build(int slot, CompositeBook into) {
        long[] slotBids = bids[slot];
        long[] slotAsks = asks[slot];
        Arrays.fill(into.bids, NO_BID);
        Arrays.fill(into.asks, NO_ASK);

        // Ascending order and a strict comparison: a tie goes to the lower feed, then the lower LP id, so a replay gives
        // the same book.
        int at = 0;
        for (int source = 0; source < sourceCount; source++) {
            for (int band = 0; band < bands.length; band++, at++) {
                if (slotBids[at] > into.bids[band]) {
                    into.bids[band] = slotBids[at];
                    bidSources[band] = source;
                }
                if (slotAsks[at] < into.asks[band]) {
                    into.asks[band] = slotAsks[at];
                    askSources[band] = source;
                }
            }
        }
        nameSources(slot, into);
    }

    private void nameSources(int slot, CompositeBook into) {
        for (int band = 0; band < bands.length; band++) {
            if (into.bids[band] == NO_BID) {
                into.bids[band] = CompositeBook.NO_PRICE;
                into.asks[band] = CompositeBook.NO_PRICE;
                continue;
            }
            int bidSource = bidSources[band];
            into.bidFeeds[band] = bidSource / idsPerFeed;
            into.bidLpIds[band] = bidSource % idsPerFeed;
            into.bidQuoteIds[band] = quoteIds[slot][bidSource];
            int askSource = askSources[band];
            into.askFeeds[band] = askSource / idsPerFeed;
            into.askLpIds[band] = askSource % idsPerFeed;
            into.askQuoteIds[band] = quoteIds[slot][askSource];
        }
    }

    private int source(int feed, int lpId) {
        return feed * idsPerFeed + lpId;
    }

    /** The quote's smallest level of at least {@code volume}, or -1. Does not assume the levels were sent in order. */
    private static int levelFor(LadderQuote quote, long volume) {
        int best = -1;
        for (int level = 0; level < quote.levelCount; level++) {
            if (quote.volumes[level] >= volume && (best < 0 || quote.volumes[level] < quote.volumes[best])) {
                best = level;
            }
        }
        return best;
    }
}
