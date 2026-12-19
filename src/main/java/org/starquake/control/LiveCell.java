package org.starquake.control;

import org.starquake.codec.ClientQuote;
import org.starquake.codec.SendReason;
import org.starquake.refdata.StandardBands;

import java.util.concurrent.TimeUnit;

/**
 * What a pair and tier was last sent, as heard on the wire. There may be 50,000 quotes a second, so {@link #onQuote} only
 * copies numbers. What the panel sees is made from them four times a second.
 */
final class LiveCell {
    private final long[] bids = new long[StandardBands.COUNT];
    /** 0 where there is no price. */
    private final long[] asks = new long[StandardBands.COUNT];
    private final RateMeter quotes;
    private final RateMeter breakouts;
    private boolean heard;
    private long heardAtNanos;
    private long revision;

    LiveCell(long now) {
        quotes = new RateMeter(now);
        breakouts = new RateMeter(now);
    }

    void onQuote(ClientQuote quote, long now) {
        heard = true;
        heardAtNanos = now;
        revision = quote.configRevision;
        quotes.count();
        if (quote.sendReason == SendReason.BREAKOUT.id) {
            breakouts.count();
        }
        for (int band = 0; band < StandardBands.COUNT; band++) {
            asks[band] = 0;
            for (int i = 0; i < quote.bandCount; i++) {
                if (quote.volumes[i] == StandardBands.volume(band)) {
                    bids[band] = quote.bids[i];
                    asks[band] = quote.asks[i];
                }
            }
        }
    }

    boolean heard() {
        return heard;
    }

    /** Null until something has been heard, as is {@link #ageMillis}. */
    Long revision() {
        return heard ? revision : null;
    }

    Long ageMillis(long now) {
        return heard ? TimeUnit.NANOSECONDS.toMillis(now - heardAtNanos) : null;
    }

    /** Bid and ask for each band, or null for a band without a price. Null if there is no price at all. */
    long[][] prices() {
        long[][] prices = null;
        for (int band = 0; band < StandardBands.COUNT; band++) {
            if (asks[band] != 0) {
                prices = prices == null ? new long[StandardBands.COUNT][] : prices;
                prices[band] = new long[]{bids[band], asks[band]};
            }
        }
        return prices;
    }

    /** Call it, and the next, once for every snapshot. */
    double quotesPerSecond(long now) {
        return quotes.perSecond(now);
    }

    double breakoutsPerSecond(long now) {
        return breakouts.perSecond(now);
    }
}
