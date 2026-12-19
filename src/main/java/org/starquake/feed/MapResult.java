package org.starquake.feed;

/** How {@link VendorMapper#map} got on with a tick. */
public enum MapResult {
    OK(true),
    UNKNOWN_SYMBOL(false),
    UNKNOWN_LP(false),
    /** Our format cannot hold the price exactly. */
    PRICE_OUT_OF_RANGE(true),
    TOO_MANY_BANDS(true);

    /** Whether we know whose price, for which pair, the tick was meant to replace. */
    public final boolean sourceKnown;

    MapResult(boolean sourceKnown) {
        this.sourceKnown = sourceKnown;
    }
}
