package org.starquake.engine;

import org.starquake.codec.ClientQuote;
import org.starquake.config.TierConfig;

/**
 * Turns what the market says about one pair into what one tier is shown. It depends on nothing but its arguments and
 * remembers nothing, so it can price a single request as well as a stream.
 *
 * <p>A mid or a half spread may end in half a unit. So it counts in half units, where both are whole, until it rounds.
 */
public final class TierPricer {
    private TierPricer() {
    }

    /**
     * @param book      read only. Its bands are our standard ones
     * @param tickUnits the pair's smallest price step
     * @param into      only the bands are written. With none left, the quote tells the client to stop
     * @return the bands shown, as a set of bits: bit 0 is the book's smallest band
     */
    public static int price(CompositeBook book, TierConfig config, long tickUnits, ClientQuote into) {
        into.bandCount = 0;
        if (!config.enabled) {
            return 0;
        }
        int shown = 0;
        for (int band = 0; band < book.bandCount; band++) {
            if (book.volumes[band] <= config.maxVolume && priceBand(book, band, config, tickUnits, into)) {
                shown |= 1 << band;
            }
        }
        return shown;
    }

    /** Adds the band to the quote, or returns false if the tier must not see it. */
    private static boolean priceBand(CompositeBook book, int band, TierConfig config, long tickUnits,
                                     ClientQuote into) {
        // Against a crossed price a client could buy from us and sell back to us at a profit, both at once.
        if (!book.hasPrice(band) || book.isCrossed(band)) {
            return false;
        }
        long bid = book.bids[band];
        long ask = book.asks[band];
        long doubleMid = bid + ask + 2 * config.skewTicks * tickUnits;
        // Twice the half spread is the whole spread.
        long spread = Math.max(ask - bid + 2 * config.markupTicks[band] * tickUnits, config.minSpreadTicks * tickUnits);
        // Checked before rounding: rounding adds up to two ticks, depending on where the mid is, so a price on the
        // limit would come and go.
        if (spread > config.maxSpreadTicks * tickUnits) {
            return false;
        }
        // Both round away from the mid, so rounding never gives anything away. Floor and ceiling, not plain division,
        // which rounds a negative number the wrong way.
        long ourBid = Math.floorDiv(doubleMid - spread, 2 * tickUnits) * tickUnits;
        if (ourBid <= 0) {
            return false;
        }
        int at = into.bandCount++;
        into.volumes[at] = book.volumes[band];
        into.bids[at] = ourBid;
        into.asks[at] = Math.ceilDiv(doubleMid + spread, 2 * tickUnits) * tickUnits;
        return true;
    }
}
