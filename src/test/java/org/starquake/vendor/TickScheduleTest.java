package org.starquake.vendor;

import org.junit.jupiter.api.Test;

import java.util.HashSet;
import java.util.Set;
import java.util.SplittableRandom;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class TickScheduleTest {
    private final TickSchedule schedule = new TickSchedule(new SplittableRandom(1));

    @Test
    void aRoundHoldsEverySourceAsOftenAsItsPairsWeight() {
        int[] counts = new int[SimMarket.SOURCES];
        for (int i = 0; i < 2 * schedule.roundLength(); i++) {
            counts[schedule.nextSource()]++;
        }

        for (int source = 0; source < counts.length; source++) {
            assertEquals(2 * SimMarket.PAIRS.get(SimMarket.pairIndex(source)).weight(), counts[source]);
        }
    }

    @Test
    void eurUsdIsByFarTheBusiestAndNoPairIsQuiet() {
        int total = SimMarket.PAIRS.stream().mapToInt(SimPair::weight).sum();
        for (SimPair pair : SimMarket.PAIRS) {
            assertTrue(200_000L * pair.weight() / total >= 1_000, pair.symbol());
            assertTrue(pair.symbol().equals("EURUSD") || 2 * pair.weight() < SimMarket.PAIRS.getFirst().weight(),
                    pair.symbol());
        }
    }

    @Test
    void theLpsOfAPairComeInAnyOrder() {
        Set<Integer> followers = new HashSet<>();
        int previousLp = 0;
        for (int i = 0; i < schedule.roundLength(); i++) {
            int source = schedule.nextSource();
            if (SimMarket.pairIndex(source) == 0) {
                int lp = SimMarket.lpIndex(source);
                followers.add(10 * previousLp + lp);
                previousLp = lp;
            }
        }

        assertEquals(25, followers.size(), "every LP follows every LP at some time");
    }
}
