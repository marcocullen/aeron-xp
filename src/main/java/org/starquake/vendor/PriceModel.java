package org.starquake.vendor;

import java.util.SplittableRandom;
import java.util.concurrent.TimeUnit;

/**
 * Where the market is, and where each LP thinks it is. Every currency has one value and a pair's mid is the ratio of
 * two, so the crosses always agree: EURJPY is EURUSD times USDJPY.
 *
 * <p>It moves with time, not with ticks, so a busier feed is not a wilder market. The same seed gives the same prices
 * at the same time, however often it is asked.
 *
 * <p>Mids and spreads are in thousandths of a tick, so that small moves and differences between LPs are not lost before
 * the price is rounded.
 */
final class PriceModel {
    static final int UNITS_PER_TICK = 1_000;
    static final long STEP_NANOS = TimeUnit.MILLISECONDS.toNanos(2);

    /** A tick is the fifth decimal of the ratio. Values stay below 2.6e10, so the product fits a long. */
    private static final long UNITS_PER_RATIO = 100_000L * UNITS_PER_TICK;

    // Moves are in parts per billion: one basis point is 100,000.
    private static final long BILLION = 1_000_000_000L;
    /** Uniform steps up to this either way make 0.3 basis points in a second: 30,000 x sqrt(3) / sqrt(500). */
    private static final int MAX_STEP = 2_324;
    private static final int MIN_JUMP = 300_000;
    private static final int MAX_JUMP = 1_000_000;
    /** The chance of a jump is one in this at each step, which makes one every 20 seconds on average. */
    private static final int STEPS_PER_JUMP = 10_000;

    /** How wide each LP is, against the tightest. Who is the tightest differs by pair. */
    private static final int[] LP_WIDTH_PERCENT = {100, 110, 120, 135, 150};

    private final SplittableRandom random;
    private final SimCurrency[] currencies = SimCurrency.values();
    private final long[] values = new long[currencies.length];
    /** How far each source is from the mid. */
    private final long[] offsets = new long[SimMarket.SOURCES];

    private long nextStepNanos = STEP_NANOS;
    private int nextOffset;

    PriceModel(SplittableRandom random) {
        this.random = random;
        for (SimCurrency currency : currencies) {
            values[currency.ordinal()] = currency.openingValue;
        }
        for (int source = 0; source < offsets.length; source++) {
            int max = maxOffset(source);
            offsets[source] = random.nextInt(-max, max + 1);
        }
    }

    /** @param nanos time since the start. The work is in proportion to the time since the last call */
    void advanceTo(long nanos) {
        while (nextStepNanos <= nanos) {
            step();
            nextStepNanos += STEP_NANOS;
        }
    }

    long mid(int pairIndex) {
        SimPair pair = SimMarket.PAIRS.get(pairIndex);
        return value(pair.base()) * UNITS_PER_RATIO / value(pair.quote());
    }

    /** The mid as this LP sees it. */
    long mid(int pairIndex, int lpIndex) {
        return mid(pairIndex) + offsets[SimMarket.source(pairIndex, lpIndex)];
    }

    long halfSpread(int pairIndex, int lpIndex) {
        int width = LP_WIDTH_PERCENT[(pairIndex + lpIndex) % LP_WIDTH_PERCENT.length];
        return (long) SimMarket.PAIRS.get(pairIndex).halfSpread() * UNITS_PER_TICK * width / 100;
    }

    long value(SimCurrency currency) {
        return values[currency.ordinal()];
    }

    private void step() {
        for (int i = 0; i < values.length; i++) {
            move(i, random.nextInt(-MAX_STEP, MAX_STEP + 1));
        }
        if (random.nextInt(STEPS_PER_JUMP) == 0) {
            int size = random.nextInt(MIN_JUMP, MAX_JUMP + 1);
            move(random.nextInt(values.length), random.nextBoolean() ? size : -size);
        }
        stepOneOffset();
    }

    private void move(int currency, int partsPerBillion) {
        long moved = values[currency] + values[currency] * partsPerBillion / BILLION;
        // A walk has no bounds of its own. These are never met in a run of days, and prove that nothing can overflow.
        long opening = currencies[currency].openingValue;
        if (moved >= opening / 2 && moved <= opening * 2) {
            values[currency] = moved;
        }
    }

    /** One source at a time, so each has its turn every 280 ms and takes many seconds to cross its range. */
    private void stepOneOffset() {
        int max = maxOffset(nextOffset);
        int maxStep = max / 4;
        long moved = offsets[nextOffset] + random.nextInt(-maxStep, maxStep + 1);
        offsets[nextOffset] = Math.clamp(moved, -max, max);
        nextOffset = (nextOffset + 1) % offsets.length;
    }

    /**
     * Half the tightest half spread. Two LPs can then never cross while both are up to date, only when one has not yet
     * followed a move.
     */
    private static int maxOffset(int source) {
        return SimMarket.PAIRS.get(SimMarket.pairIndex(source)).halfSpread() * UNITS_PER_TICK / 2;
    }
}
