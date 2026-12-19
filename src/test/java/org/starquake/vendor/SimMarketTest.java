package org.starquake.vendor;

import org.junit.jupiter.api.Test;
import org.starquake.refdata.LpRegistry;
import org.starquake.refdata.PairRegistry;

import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

/** The vendor's lists are its own, but we must know everything on them, and miss nothing. */
class SimMarketTest {
    @Test
    void streamsExactlyThePairsWeKnow() {
        PairRegistry ours = PairRegistry.DEFAULT;

        assertEquals(IntStream.rangeClosed(1, ours.maxPairId()).mapToObj(ours::symbol).collect(Collectors.toSet()),
                SimMarket.PAIRS.stream().map(SimPair::symbol).collect(Collectors.toSet()));
        assertEquals(ours.maxPairId(), SimMarket.PAIRS.size());
    }

    @Test
    void streamsExactlyTheLpsWeKnow() {
        for (String code : SimMarket.LP_CODES) {
            assertNotEquals(LpRegistry.UNKNOWN, LpRegistry.DEFAULT.lpId(LpRegistry.key(code)), code);
        }
        assertEquals(LpRegistry.DEFAULT.maxLpId(), Set.copyOf(SimMarket.LP_CODES).size());
    }

    @Test
    void quotesWholeTicksOfOurs() {
        for (SimPair pair : SimMarket.PAIRS) {
            int pairId = PairRegistry.DEFAULT.pairId(PairRegistry.key(pair.symbol()));
            long vendorTick = Math.round(1e8 * Math.pow(10, pair.exponent()));
            assertEquals(PairRegistry.DEFAULT.tickUnits(pairId), vendorTick, pair.symbol());
        }
    }
}
