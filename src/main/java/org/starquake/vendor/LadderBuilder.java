package org.starquake.vendor;

/** Turns a mid into a ladder of size bands, wider the larger the size. Reuses its arrays: no allocation per tick. */
final class LadderBuilder {
    private static final long[] SIZES = {1_000_000, 5_000_000, 10_000_000, 25_000_000};

    private final long[] bids = new long[SIZES.length];
    private final long[] asks = new long[SIZES.length];

    /**
     * The arguments are in {@link PriceModel#UNITS_PER_TICK parts of a tick}, the prices in whole ticks. The bid is
     * rounded down and the ask up, as an LP would.
     */
    void build(long mid, long halfSpread) {
        for (int band = 0; band < SIZES.length; band++) {
            long half = halfSpread * (band + 1);
            bids[band] = Math.floorDiv(mid - half, PriceModel.UNITS_PER_TICK);
            asks[band] = Math.ceilDiv(mid + half, PriceModel.UNITS_PER_TICK);
        }
    }

    int bandCount() {
        return SIZES.length;
    }

    long size(int band) {
        return SIZES[band];
    }

    long bid(int band) {
        return bids[band];
    }

    long ask(int band) {
        return asks[band];
    }
}
