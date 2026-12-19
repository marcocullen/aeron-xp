package org.starquake.engine;

import org.starquake.codec.LadderQuote;

/**
 * Keeps the latest ladder of each source per pair and combines them. A source is one LP on one feed: the same LP reached
 * through two vendors quotes two separate prices. Bands are full amount: a source's price for size V is that of
 * its smallest band of at least V, and bands are never added together.
 *
 * <p>Belongs to the ingress thread. Allocates only the first time a source appears for a pair.
 */
public final class CompositeBuilder {
    // Indexed by slot, then by feed and LP id together.
    private final LadderQuote[][] ladders;
    private final int idsPerFeed;

    /** @param maxLpId the caller must reject any quote with a higher LP id: the size of every rebuild depends on it */
    public CompositeBuilder(int slotCount, int feedCount, int maxLpId) {
        idsPerFeed = maxLpId + 1;
        ladders = new LadderQuote[slotCount][feedCount * idsPerFeed];
    }

    /**
     * Replaces the source's ladder for this pair with {@code quote}, then rebuilds the pair's composite into
     * {@code into}. A quote with no bands withdraws the source.
     */
    public void update(int slot, int feed, LadderQuote quote, CompositeBook into) {
        store(slot, feed * idsPerFeed + quote.lpId, quote);

        into.pairId = quote.pairId;
        into.sourceTimeNanos = quote.sourceTimeNanos;
        into.quoteId = quote.quoteId;
        collectVolumes(ladders[slot], into);
        for (int i = 0; i < into.levelCount; i++) {
            fillBest(ladders[slot], i, into);
        }
    }

    private void store(int slot, int source, LadderQuote quote) {
        LadderQuote ladder = ladders[slot][source];
        if (ladder == null) {
            ladder = new LadderQuote();
            ladders[slot][source] = ladder;
        }
        ladder.levelCount = quote.levelCount;
        System.arraycopy(quote.volumes, 0, ladder.volumes, 0, quote.levelCount);
        System.arraycopy(quote.bids, 0, ladder.bids, 0, quote.levelCount);
        System.arraycopy(quote.asks, 0, ladder.asks, 0, quote.levelCount);
    }

    /** The sorted union of every source's band sizes, keeping the smallest if there are too many. */
    private static void collectVolumes(LadderQuote[] bySource, CompositeBook into) {
        int count = 0;
        for (LadderQuote ladder : bySource) {
            if (ladder == null) {
                continue;
            }
            for (int level = 0; level < ladder.levelCount; level++) {
                long volume = ladder.volumes[level];
                int at = 0;
                while (at < count && into.volumes[at] < volume) {
                    at++;
                }
                if (at == CompositeBook.MAX_LEVELS || (at < count && into.volumes[at] == volume)) {
                    continue;
                }
                int moved = Math.min(count, CompositeBook.MAX_LEVELS - 1) - at;
                System.arraycopy(into.volumes, at, into.volumes, at + 1, moved);
                into.volumes[at] = volume;
                count = Math.min(count + 1, CompositeBook.MAX_LEVELS);
            }
        }
        into.levelCount = count;
    }

    // Every volume came from some ladder, so at least that source covers it.
    private void fillBest(LadderQuote[] bySource, int i, CompositeBook into) {
        long volume = into.volumes[i];
        long bestBid = Long.MIN_VALUE;
        long bestAsk = Long.MAX_VALUE;
        int bidSource = 0;
        int askSource = 0;
        // Ascending order and a strict comparison: a tie goes to the lower feed, then the lower LP id, so a replay
        // gives the same book.
        for (int source = 0; source < bySource.length; source++) {
            LadderQuote ladder = bySource[source];
            if (ladder == null) {
                continue;
            }
            int band = bandFor(ladder, volume);
            if (band < 0) {
                continue;
            }
            if (ladder.bids[band] > bestBid) {
                bestBid = ladder.bids[band];
                bidSource = source;
            }
            if (ladder.asks[band] < bestAsk) {
                bestAsk = ladder.asks[band];
                askSource = source;
            }
        }
        into.bids[i] = bestBid;
        into.bidFeeds[i] = bidSource / idsPerFeed;
        into.bidLpIds[i] = bidSource % idsPerFeed;
        into.asks[i] = bestAsk;
        into.askFeeds[i] = askSource / idsPerFeed;
        into.askLpIds[i] = askSource % idsPerFeed;
    }

    /** The smallest band of at least {@code volume}, or -1. Does not assume the bands were sent in order. */
    private static int bandFor(LadderQuote ladder, long volume) {
        int best = -1;
        for (int level = 0; level < ladder.levelCount; level++) {
            if (ladder.volumes[level] >= volume && (best < 0 || ladder.volumes[level] < ladder.volumes[best])) {
                best = level;
            }
        }
        return best;
    }
}
