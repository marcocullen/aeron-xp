package org.starquake.vendor;

import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.SplittableRandom;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PriceModelTest {
    private static final long SECOND = TimeUnit.SECONDS.toNanos(1);
    private static final double BPS = 10_000;

    private final PriceModel model = model(1);

    @Test
    void theCrossesAgreeToAFractionOfATick() {
        Map<String, Integer> pairs = new HashMap<>();
        for (int i = 0; i < SimMarket.PAIRS.size(); i++) {
            pairs.put(SimMarket.PAIRS.get(i).symbol(), i);
        }
        int triangles = 0;
        for (int second = 0; second < 300; second++) {
            model.advanceTo(second * SECOND);
            for (SimPair first : SimMarket.PAIRS) {
                for (SimPair other : SimMarket.PAIRS) {
                    Integer cross = pairs.get(first.base().name() + other.quote());
                    if (first.quote() != other.base() || cross == null) {
                        continue;
                    }
                    double product = (double) model.mid(pairs.get(first.symbol()))
                            * model.mid(pairs.get(other.symbol())) / (100_000.0 * PriceModel.UNITS_PER_TICK);
                    assertEquals(product, model.mid(cross), PriceModel.UNITS_PER_TICK / 100.0,
                            first.symbol() + " x " + other.symbol());
                    triangles++;
                }
            }
        }
        // Every three of the eight currencies make one.
        assertEquals(56 * 300, triangles);
    }

    @Test
    void opensWhereTheMarketIs() {
        assertEquals(108_500, model.mid(0) / PriceModel.UNITS_PER_TICK);
        assertEquals(150_000, Math.round((double) model.mid(1) / PriceModel.UNITS_PER_TICK));
    }

    @Test
    void theSameSeedGivesTheSamePricesHoweverOftenItIsAsked() {
        PriceModel often = model(7);
        PriceModel seldom = model(7);
        for (long nanos = 0; nanos <= 60 * SECOND; nanos += 50_000) {
            often.advanceTo(nanos);
        }
        for (long nanos = 0; nanos <= 60 * SECOND; nanos += SECOND / 10) {
            seldom.advanceTo(nanos);
        }

        assertArrayEquals(lpMids(seldom), lpMids(often));
        assertFalse(Arrays.equals(lpMids(model(7)), lpMids(often)), "it did not move");
        assertFalse(Arrays.equals(lpMids(model(8)), lpMids(model(7))), "another seed, the same prices");
    }

    /** Half an hour, step by step. A move is a jump if it is far more than a step could be. */
    @Test
    void driftsAThirdOfABasisPointASecondAndJumpsNowAndThen() {
        int seconds = 1_800;
        SimCurrency[] currencies = SimCurrency.values();
        double sumOfSquares = 0;
        int jumps = 0;
        Set<SimCurrency> jumped = new HashSet<>();
        double[] drift = new double[currencies.length];
        long nanos = 0;
        for (int second = 0; second < seconds; second++) {
            Arrays.fill(drift, 0);
            for (long end = nanos + SECOND; nanos < end; ) {
                long[] before = values();
                nanos += PriceModel.STEP_NANOS;
                model.advanceTo(nanos);
                for (int i = 0; i < currencies.length; i++) {
                    double bps = BPS * (model.value(currencies[i]) - before[i]) / before[i];
                    if (Math.abs(bps) < 0.1) {
                        drift[i] += bps;
                        continue;
                    }
                    jumps++;
                    jumped.add(currencies[i]);
                    // The ordinary step of that moment comes on top.
                    assertTrue(Math.abs(bps) > 2.97 && Math.abs(bps) < 10.03, currencies[i] + " jumped " + bps);
                }
            }
            for (double bps : drift) {
                sumOfSquares += bps * bps;
            }
        }

        assertEquals(0.3, Math.sqrt(sumOfSquares / (seconds * currencies.length)), 0.01);
        assertEquals(seconds / 20, jumps, 25);
        assertEquals(Set.of(currencies), jumped);
    }

    @Test
    void lpsDifferButStayWithinHalfTheTightestSpread() {
        long[] first = offsets(model);
        for (int second = 0; second < 600; second++) {
            model.advanceTo(second * SECOND);
            for (int pair = 0; pair < SimMarket.PAIRS.size(); pair++) {
                long max = SimMarket.PAIRS.get(pair).halfSpread() * PriceModel.UNITS_PER_TICK / 2;
                Set<Long> seen = new HashSet<>();
                for (int lp = 0; lp < SimMarket.LP_CODES.size(); lp++) {
                    assertTrue(Math.abs(model.mid(pair, lp) - model.mid(pair)) <= max);
                    assertTrue(model.halfSpread(pair, lp) >= 2 * max);
                    seen.add(model.mid(pair, lp));
                }
                assertTrue(seen.size() > 1, "all LPs agree on " + SimMarket.PAIRS.get(pair));
            }
        }
        assertFalse(Arrays.equals(first, offsets(model)), "the offsets never change");
    }

    @Test
    void everyLpHasASpreadOfItsOwnAndTheTightestDiffersByPair() {
        Set<Integer> tightest = new HashSet<>();
        for (int pair = 0; pair < SimMarket.PAIRS.size(); pair++) {
            long stated = SimMarket.PAIRS.get(pair).halfSpread() * PriceModel.UNITS_PER_TICK;
            Set<Long> spreads = new HashSet<>();
            for (int lp = 0; lp < SimMarket.LP_CODES.size(); lp++) {
                spreads.add(model.halfSpread(pair, lp));
                if (model.halfSpread(pair, lp) == stated) {
                    tightest.add(lp);
                }
            }
            assertEquals(SimMarket.LP_CODES.size(), spreads.size());
        }
        assertEquals(SimMarket.LP_CODES.size(), tightest.size());
    }

    /** Values are kept between half and double their opening, so these are the largest products there can be. */
    @Test
    void theLargestValuesCannotOverflow() {
        for (SimCurrency currency : SimCurrency.values()) {
            long largest = 2 * currency.openingValue;
            Math.multiplyExact(largest, 100_000L * PriceModel.UNITS_PER_TICK);
            Math.multiplyExact(largest, 1_000_000L);
        }
    }

    private long[] values() {
        return Arrays.stream(SimCurrency.values()).mapToLong(model::value).toArray();
    }

    private static long[] lpMids(PriceModel model) {
        long[] mids = new long[SimMarket.SOURCES];
        for (int source = 0; source < mids.length; source++) {
            mids[source] = model.mid(SimMarket.pairIndex(source), SimMarket.lpIndex(source));
        }
        return mids;
    }

    private static long[] offsets(PriceModel model) {
        long[] offsets = lpMids(model);
        for (int source = 0; source < offsets.length; source++) {
            offsets[source] -= model.mid(SimMarket.pairIndex(source));
        }
        return offsets;
    }

    private static PriceModel model(long seed) {
        return new PriceModel(new SplittableRandom(seed));
    }
}
