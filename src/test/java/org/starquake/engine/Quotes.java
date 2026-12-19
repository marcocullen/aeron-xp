package org.starquake.engine;

import org.starquake.codec.LadderQuote;
import org.starquake.sbe.InstrumentType;

/** Builds quotes for tests. Each band is {volume, bid, ask}. */
final class Quotes {
    private Quotes() {
    }

    static LadderQuote quote(int pairId, int lpId, long[]... bands) {
        LadderQuote quote = new LadderQuote();
        quote.pairId = pairId;
        quote.lpId = lpId;
        quote.instrumentType = InstrumentType.SPOT;
        quote.levelCount = bands.length;
        for (int i = 0; i < bands.length; i++) {
            quote.volumes[i] = bands[i][0];
            quote.bids[i] = bands[i][1];
            quote.asks[i] = bands[i][2];
        }
        return quote;
    }

    static long[] band(long volume, long bid, long ask) {
        return new long[] {volume, bid, ask};
    }
}
