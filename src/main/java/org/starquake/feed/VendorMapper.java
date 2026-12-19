package org.starquake.feed;

import org.starquake.codec.LadderQuote;
import org.starquake.refdata.LpRegistry;
import org.starquake.refdata.PairRegistry;
import org.starquake.sbe.InstrumentType;
import org.starquake.vendor.sbe.VendorTickDecoder;

/**
 * Translates the vendor's tick into our quote: text codes to ids, and {@code mantissa x 10^exponent} prices to units of
 * 1e-8. It never rounds: a price that cannot be held exactly is rejected.
 *
 * <p>Not thread safe.
 */
public final class VendorMapper {
    private static final int PRICE_DECIMALS = 8;
    private static final long[] POW10 = powersOfTen();

    private final PairRegistry pairs;
    private final LpRegistry lps;

    // Bands are converted here first, so a bad price in a late band leaves the target untouched.
    private final long[] volumes = new long[LadderQuote.MAX_LEVELS];
    private final long[] bids = new long[LadderQuote.MAX_LEVELS];
    private final long[] asks = new long[LadderQuote.MAX_LEVELS];

    public VendorMapper(PairRegistry pairs, LpRegistry lps) {
        this.pairs = pairs;
        this.lps = lps;
    }

    /**
     * @param tick freshly wrapped over a complete message: its bands can only be read once per wrap
     * @return {@link MapResult#OK}, or why the tick was rejected, in which case {@code into} is untouched
     */
    public MapResult map(VendorTickDecoder tick, LadderQuote into) {
        long symbol = 0;
        for (int i = 0; i < PairRegistry.SYMBOL_LENGTH; i++) {
            symbol = PairRegistry.append(symbol, tick.symbol(i));
        }
        int pairId = pairs.pairId(symbol);
        if (pairId == PairRegistry.UNKNOWN) {
            return MapResult.UNKNOWN_SYMBOL;
        }

        int lpCode = 0;
        for (int i = 0; i < LpRegistry.CODE_LENGTH; i++) {
            lpCode = LpRegistry.append(lpCode, tick.lpCode(i));
        }
        int lpId = lps.lpId(lpCode);
        if (lpId == LpRegistry.UNKNOWN) {
            return MapResult.UNKNOWN_LP;
        }

        int shift = PRICE_DECIMALS + tick.exponent();
        if (shift < 0 || shift >= POW10.length) {
            return MapResult.BAD_PRICE;
        }
        long factor = POW10[shift];
        long maxMantissa = Long.MAX_VALUE / factor;

        VendorTickDecoder.BandsDecoder bands = tick.bands();
        int count = bands.count();
        if (count > LadderQuote.MAX_LEVELS) {
            return MapResult.TOO_MANY_BANDS;
        }
        for (int i = 0; i < count; i++) {
            bands.next();
            long bid = bands.bidMantissa();
            long ask = bands.askMantissa();
            if (bid <= 0 || ask <= 0 || bid > maxMantissa || ask > maxMantissa) {
                return MapResult.BAD_PRICE;
            }
            volumes[i] = bands.size();
            bids[i] = bid * factor;
            asks[i] = ask * factor;
        }

        into.quoteId = tick.sequence();
        into.sourceTimeNanos = tick.sendTimeNanos();
        into.pairId = pairId;
        into.lpId = lpId;
        into.instrumentType = InstrumentType.SPOT;
        into.levelCount = count;
        System.arraycopy(volumes, 0, into.volumes, 0, count);
        System.arraycopy(bids, 0, into.bids, 0, count);
        System.arraycopy(asks, 0, into.asks, 0, count);
        return MapResult.OK;
    }

    private static long[] powersOfTen() {
        long[] powers = new long[19];
        powers[0] = 1;
        for (int i = 1; i < powers.length; i++) {
            powers[i] = powers[i - 1] * 10;
        }
        return powers;
    }
}
