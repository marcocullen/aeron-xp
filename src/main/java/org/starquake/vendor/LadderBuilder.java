package org.starquake.vendor;

/** Turns a mid into a ladder of size bands, wider the larger the size. Reuses its arrays: no allocation per tick. */
public final class LadderBuilder {
    private static final long[] SIZES = {1_000_000, 5_000_000, 10_000_000, 25_000_000};

    private final long[] bids = new long[SIZES.length];
    private final long[] asks = new long[SIZES.length];

    public void build(long mid, long halfSpread) {
        for (int band = 0; band < SIZES.length; band++) {
            long half = halfSpread * (band + 1);
            bids[band] = mid - half;
            asks[band] = mid + half;
        }
    }

    public int bandCount() {
        return SIZES.length;
    }

    public long size(int band) {
        return SIZES[band];
    }

    public long bid(int band) {
        return bids[band];
    }

    public long ask(int band) {
        return asks[band];
    }
}
