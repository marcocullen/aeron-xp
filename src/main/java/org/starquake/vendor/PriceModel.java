package org.starquake.vendor;

import java.util.List;
import java.util.SplittableRandom;

/** A seeded random walk of each pair's mid. The same seed gives the same prices, so tests and demos repeat. */
public final class PriceModel {
    private static final int MAX_STEP = 3;

    private final SplittableRandom random;
    private final long[] mids;

    public PriceModel(List<SimPair> pairs, long seed) {
        this.random = new SplittableRandom(seed);
        this.mids = pairs.stream().mapToLong(SimPair::openingMid).toArray();
    }

    /** Moves the pair's mid by up to three points either way and returns it. */
    public long nextMid(int pairIndex) {
        return mids[pairIndex] += random.nextInt(-MAX_STEP, MAX_STEP + 1);
    }
}
