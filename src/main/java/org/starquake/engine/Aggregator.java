package org.starquake.engine;

/**
 * Turns the latest prices of every source for one pair into one book. It runs only for a pair that is about to be
 * priced, never for every quote.
 */
@FunctionalInterface
public interface Aggregator {
    /**
     * @param quotes read only
     * @param into   reused, so every band must be written, with {@link CompositeBook#NO_PRICE} on both sides where
     *               there is no price, and {@link CompositeBook#NO_SOURCE} as the feed of any price that did not come
     *               from one source alone. The caller fills in the pair id
     */
    void aggregate(LatestQuotes quotes, int slot, CompositeBook into);
}
