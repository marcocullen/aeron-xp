package org.starquake.engine;

import org.starquake.codec.LadderQuote;

import java.util.Arrays;

/**
 * The latest prices of each source, per pair. A new quote overwrites the source's last one, and that is all conflation
 * is. What the prices of several sources add up to is the {@link Aggregator}'s business, not this class's.
 *
 * <p>A source is one LP on one feed: the same LP reached through two vendors quotes two separate prices. Sources are
 * numbered by feed, then by LP id.
 *
 * <p>Prices are kept per standard band, not per level the LP sent. Levels are full amount: a source's price for size V
 * is that of its smallest level of at least V, and levels are never added together.
 *
 * <p>Not thread safe. Allocates nothing after construction.
 */
public final class LatestQuotes {
    // Chosen so that a source with no price loses every comparison for the best one.
    public static final long NO_BID = 0;
    public static final long NO_ASK = Long.MAX_VALUE;

    private final long[] bands;
    private final int idsPerFeed;
    private final int sourceCount;

    // One array per slot, holding every band of source 0, then of source 1, and so on, so that reading all sources of a
    // pair reads memory in order.
    private final long[][] bids;
    private final long[][] asks;
    // Indexed by slot, then source.
    private final long[][] quoteIds;

    /**
     * @param maxLpId the caller must reject any quote with a higher LP id: it would land on another feed's source
     * @param bands   the sizes we price, ascending
     */
    public LatestQuotes(int slotCount, int feedCount, int maxLpId, long... bands) {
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
     * @return true if it had any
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

    public int bandCount() {
        return bands.length;
    }

    /** Includes sources that have never quoted: they have no price in any band. */
    public int sourceCount() {
        return sourceCount;
    }

    /** @return the source's bid, or {@link #NO_BID} */
    public long bid(int slot, int source, int band) {
        return bids[slot][source * bands.length + band];
    }

    /** @return the source's ask, or {@link #NO_ASK}. A source has both sides of a band or neither */
    public long ask(int slot, int source, int band) {
        return asks[slot][source * bands.length + band];
    }

    /** The id of the last quote stored for the source. Only meaningful while the source has a price. */
    public long quoteId(int slot, int source) {
        return quoteIds[slot][source];
    }

    public int feedOf(int source) {
        return source / idsPerFeed;
    }

    public int lpIdOf(int source) {
        return source % idsPerFeed;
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
