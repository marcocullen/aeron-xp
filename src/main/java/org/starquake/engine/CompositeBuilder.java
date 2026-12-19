package org.starquake.engine;

import org.starquake.codec.LadderQuote;

import java.util.Arrays;

/**
 * Keeps each LP's latest ladder per pair and combines them. Bands are full amount: an LP's price for size V is that of
 * its smallest band of at least V, and bands are never added together.
 *
 * <p>Belongs to the ingress thread. Allocates only the first time an LP appears for a pair.
 */
public final class CompositeBuilder {
    // Indexed by slot, then by LP id.
    private final LadderQuote[][] ladders;

    public CompositeBuilder(int slotCount) {
        ladders = new LadderQuote[slotCount][0];
    }

    /** Replaces the LP's ladder for this pair with {@code quote}, then rebuilds the pair's composite into {@code into}. */
    public void update(int slot, LadderQuote quote, CompositeBook into) {
        store(slot, quote);

        into.pairId = quote.pairId;
        into.sourceTimeNanos = quote.sourceTimeNanos;
        into.quoteId = quote.quoteId;
        collectVolumes(ladders[slot], into);
        for (int i = 0; i < into.levelCount; i++) {
            fillBest(ladders[slot], i, into);
        }
    }

    private void store(int slot, LadderQuote quote) {
        LadderQuote[] byLp = ladders[slot];
        if (quote.lpId >= byLp.length) {
            byLp = Arrays.copyOf(byLp, quote.lpId + 1);
            ladders[slot] = byLp;
        }
        LadderQuote ladder = byLp[quote.lpId];
        if (ladder == null) {
            ladder = new LadderQuote();
            byLp[quote.lpId] = ladder;
        }
        ladder.levelCount = quote.levelCount;
        System.arraycopy(quote.volumes, 0, ladder.volumes, 0, quote.levelCount);
        System.arraycopy(quote.bids, 0, ladder.bids, 0, quote.levelCount);
        System.arraycopy(quote.asks, 0, ladder.asks, 0, quote.levelCount);
    }

    /** The sorted union of every LP's band sizes, keeping the smallest if there are too many. */
    private static void collectVolumes(LadderQuote[] byLp, CompositeBook into) {
        int count = 0;
        for (LadderQuote ladder : byLp) {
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

    // Every volume came from some ladder, so at least that LP covers it.
    private static void fillBest(LadderQuote[] byLp, int i, CompositeBook into) {
        long volume = into.volumes[i];
        long bestBid = Long.MIN_VALUE;
        long bestAsk = Long.MAX_VALUE;
        int bidLpId = 0;
        int askLpId = 0;
        // Ascending LP id and a strict comparison: a tie goes to the lower id, so a replay gives the same book.
        for (int lpId = 0; lpId < byLp.length; lpId++) {
            LadderQuote ladder = byLp[lpId];
            if (ladder == null) {
                continue;
            }
            int band = bandFor(ladder, volume);
            if (band < 0) {
                continue;
            }
            if (ladder.bids[band] > bestBid) {
                bestBid = ladder.bids[band];
                bidLpId = lpId;
            }
            if (ladder.asks[band] < bestAsk) {
                bestAsk = ladder.asks[band];
                askLpId = lpId;
            }
        }
        into.bids[i] = bestBid;
        into.bidLpIds[i] = bidLpId;
        into.asks[i] = bestAsk;
        into.askLpIds[i] = askLpId;
    }

    /** The smallest band of at least {@code volume}, or -1. Does not assume the LP sent its bands in order. */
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
