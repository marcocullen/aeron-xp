package org.starquake.refdata;

import org.agrona.collections.Long2LongHashMap;

import java.util.List;

/**
 * Symbol to pair id. The six ASCII bytes of a symbol are packed into a {@code long}, so a lookup from the wire builds no
 * String and boxes nothing. Ids count from 1 in the order given. Read only after construction.
 */
public final class PairRegistry {
    public static final int UNKNOWN = -1;
    public static final int SYMBOL_LENGTH = 6;
    public static final PairRegistry DEFAULT = new PairRegistry(List.of(
            "EURUSD", "GBPUSD", "USDJPY", "AUDUSD", "USDCHF", "USDCAD", "NZDUSD",
            "EURGBP", "EURJPY", "EURCHF", "EURAUD", "EURCAD", "EURNZD",
            "GBPJPY", "GBPCHF", "GBPAUD", "GBPCAD", "GBPNZD",
            "AUDJPY", "AUDCHF", "AUDCAD", "AUDNZD",
            "NZDJPY", "NZDCHF", "NZDCAD", "CADJPY", "CADCHF", "CHFJPY"));

    public static final int TICKS_PER_PIP = 10;
    /** In our price units of 1e-8: a pip is 0.0001, but 0.01 against the yen. */
    private static final long PIP_UNITS = 10_000;
    private static final long YEN_PIP_UNITS = 1_000_000;

    private final Long2LongHashMap ids = new Long2LongHashMap(UNKNOWN);
    private final List<String> symbols;
    private final long[] tickUnits;
    private final int[] baseCurrencies;

    public PairRegistry(List<String> symbols) {
        this.symbols = List.copyOf(symbols);
        tickUnits = new long[symbols.size() + 1];
        baseCurrencies = new int[symbols.size() + 1];
        for (int i = 0; i < symbols.size(); i++) {
            String symbol = symbols.get(i);
            ids.put(key(symbol), i + 1);
            tickUnits[i + 1] = (symbol.endsWith("JPY") ? YEN_PIP_UNITS : PIP_UNITS) / TICKS_PER_PIP;
            baseCurrencies[i + 1] = CurrencyCode.of(symbol.substring(0, CurrencyCode.LENGTH));
        }
    }

    public int pairId(long key) {
        return (int) ids.get(key);
    }

    /** Every id is between 1 and this, so arrays can be indexed by it. */
    public int maxPairId() {
        return symbols.size();
    }

    /** @param pairId from 1 to {@link #maxPairId} */
    public String symbol(int pairId) {
        return symbols.get(pairId - 1);
    }

    /**
     * The smallest step of the prices we show for a pair, a tenth of a pip, in units of 1e-8.
     *
     * @param pairId from 1 to {@link #maxPairId}
     */
    public long tickUnits(int pairId) {
        return tickUnits[pairId];
    }

    /**
     * The currency that amounts are in, as a {@link CurrencyCode}.
     *
     * @param pairId from 1 to {@link #maxPairId}
     */
    public int baseCurrency(int pairId) {
        return baseCurrencies[pairId];
    }

    /** Whether any pair has this base currency. */
    public boolean isBaseCurrency(int currency) {
        for (int pairId = 1; pairId < baseCurrencies.length; pairId++) {
            if (baseCurrencies[pairId] == currency) {
                return true;
            }
        }
        return false;
    }

    /** Appends one byte to a key: start from 0 and add the symbol's bytes in order. */
    public static long append(long key, byte next) {
        return (key << 8) | (next & 0xFF);
    }

    public static long key(String symbol) {
        if (symbol.length() != SYMBOL_LENGTH) {
            throw new IllegalArgumentException("not a six letter symbol: " + symbol);
        }
        long key = 0;
        for (int i = 0; i < SYMBOL_LENGTH; i++) {
            key = append(key, (byte) symbol.charAt(i));
        }
        return key;
    }
}
