package org.starquake.feed;

import org.starquake.codec.LadderQuote;
import org.starquake.refdata.LpRegistry;
import org.starquake.refdata.PairRegistry;
import org.starquake.sbe.InstrumentType;
import org.starquake.vendor.sbe.VendorTickDecoder;

/**
 * Translates the vendor's tick into our quote: text codes to ids, and {@code mantissa x 10^exponent} prices to units of
 * 1e-8. It never rounds: a price that cannot be held exactly is rejected. Whether a price makes sense is not its concern,
 * but the {@link QuoteCleanser}'s.
 *
 * <p>Not thread safe.
 */
public final class VendorMapper {
    private static final int PRICE_DECIMALS = 8;
    private static final long[] POW10 = powersOfTen();

    private final PairRegistry pairs;
    private final LpRegistry lps;

    public VendorMapper(PairRegistry pairs, LpRegistry lps) {
        this.pairs = pairs;
        this.lps = lps;
    }

    /**
     * @param tick freshly wrapped over a complete message: its bands can only be read once per wrap
     * @param into untouched if the source is not known. On any other reject it names the source and has no levels, which
     *             makes it the withdrawal of whatever the source said before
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

        into.quoteId = tick.sequence();
        into.sourceTimeNanos = tick.sendTimeNanos();
        into.pairId = pairId;
        into.lpId = lpId;
        into.instrumentType = InstrumentType.SPOT;
        // Set last, once every band has been converted.
        into.levelCount = 0;

        int shift = PRICE_DECIMALS + tick.exponent();
        if (shift < 0 || shift >= POW10.length) {
            return MapResult.PRICE_OUT_OF_RANGE;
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
            if (!fits(bid, maxMantissa) || !fits(ask, maxMantissa)) {
                return MapResult.PRICE_OUT_OF_RANGE;
            }
            into.volumes[i] = bands.size();
            into.bids[i] = bid * factor;
            into.asks[i] = ask * factor;
        }
        into.levelCount = count;
        return MapResult.OK;
    }

    private static boolean fits(long mantissa, long maxMantissa) {
        return mantissa <= maxMantissa && mantissa >= -maxMantissa;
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
