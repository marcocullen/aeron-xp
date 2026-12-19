package org.starquake.rfq;

import org.starquake.codec.ClientQuote;
import org.starquake.refdata.ClientTier;

/**
 * The last quote of every pair for every client tier, in plain arrays. A cell is one pair for one tier. House has none: no
 * client may see it.
 *
 * <p>Quotes come from the network, so a band is kept only if its size and its bid are above 0 and its ask is above its bid.
 * The engine sends no others. If they came all the same, widening them would invent a price, so there is no price instead.
 * The bands may come in any order.
 */
final class LastQuotes {
    /**
     * Over 11 billion in our units of 1e-8, so no real price comes near it. Up to here a bid and an ask can be added, with
     * any overlay on top, and the sum fits in a {@code long}.
     */
    static final long MAX_PRICE = 1L << 60;

    private final int maxPairId;

    // By cell.
    final int[] bandCounts;
    final int[] publishers;
    final long[] storeTimes;
    final long[] sequences;
    final long[] configRevisions;
    final long[] newestSourceTimes;
    final long[] newestReceiveTimes;
    final long[] sendTimes;
    final long[] heldNanos;

    // By cell and band, see firstBand.
    final long[] volumes;
    final long[] bids;
    final long[] asks;

    LastQuotes(int maxPairId) {
        this.maxPairId = maxPairId;
        int cells = ClientTier.COUNT * (maxPairId + 1);
        bandCounts = new int[cells];
        publishers = new int[cells];
        storeTimes = new long[cells];
        sequences = new long[cells];
        configRevisions = new long[cells];
        newestSourceTimes = new long[cells];
        newestReceiveTimes = new long[cells];
        sendTimes = new long[cells];
        heldNanos = new long[cells];
        volumes = new long[cells * ClientQuote.MAX_BANDS];
        bids = new long[cells * ClientQuote.MAX_BANDS];
        asks = new long[cells * ClientQuote.MAX_BANDS];
    }

    static boolean isClientTier(int tierId) {
        return ClientTier.isKnown(tierId) && tierId != ClientTier.HOUSE.id;
    }

    int cell(int tierId, int pairId) {
        return tierId * (maxPairId + 1) + pairId;
    }

    static int firstBand(int cell) {
        return cell * ClientQuote.MAX_BANDS;
    }

    /** @return false if it is for no cell of ours, or not from this stream. The last quote then stays */
    boolean store(int tierId, int publisher, ClientQuote quote, long now) {
        int pairId = quote.pairId;
        if (!isClientTier(tierId) || quote.tierId != tierId || pairId < 1 || pairId > maxPairId
                || quote.bandCount < 0 || quote.bandCount > ClientQuote.MAX_BANDS) {
            return false;
        }
        int cell = cell(tierId, pairId);
        int first = firstBand(cell);
        int kept = 0;
        for (int band = 0; band < quote.bandCount; band++) {
            long bid = quote.bids[band];
            long ask = quote.asks[band];
            if (quote.volumes[band] > 0 && bid > 0 && ask > bid && ask <= MAX_PRICE) {
                volumes[first + kept] = quote.volumes[band];
                bids[first + kept] = bid;
                asks[first + kept] = ask;
                kept++;
            }
        }
        bandCounts[cell] = kept;
        publishers[cell] = publisher;
        storeTimes[cell] = now;
        sequences[cell] = quote.sequence;
        configRevisions[cell] = quote.configRevision;
        newestSourceTimes[cell] = quote.newestSourceTimeNanos;
        newestReceiveTimes[cell] = quote.newestReceiveTimeNanos;
        sendTimes[cell] = quote.sendTimeNanos;
        heldNanos[cell] = quote.heldNanos;
        return true;
    }

    void removeFrom(int tierId, int publisher) {
        if (!isClientTier(tierId)) {
            return;
        }
        for (int pairId = 1; pairId <= maxPairId; pairId++) {
            int cell = cell(tierId, pairId);
            if (publishers[cell] == publisher) {
                bandCounts[cell] = 0;
            }
        }
    }
}
