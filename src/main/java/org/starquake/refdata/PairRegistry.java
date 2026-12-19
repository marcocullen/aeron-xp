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
    public static final PairRegistry DEFAULT = new PairRegistry(List.of("EURUSD", "GBPUSD", "USDJPY", "AUDUSD"));

    private final Long2LongHashMap ids = new Long2LongHashMap(UNKNOWN);
    private final int maxPairId;

    public PairRegistry(List<String> symbols) {
        for (int i = 0; i < symbols.size(); i++) {
            ids.put(key(symbols.get(i)), i + 1);
        }
        maxPairId = symbols.size();
    }

    public int pairId(long key) {
        return (int) ids.get(key);
    }

    /** Every id is between 1 and this, so arrays can be indexed by it. */
    public int maxPairId() {
        return maxPairId;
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
