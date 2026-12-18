package org.starquake.vendor;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PriceAndLadderTest {
    private static final List<SimPair> PAIRS = List.of(new SimPair("EURUSD", -5, 108_500, 2));

    @Test
    void theSameSeedGivesTheSamePrices() {
        assertArrayEquals(walk(new PriceModel(PAIRS, 7)), walk(new PriceModel(PAIRS, 7)));
    }

    @Test
    void everyBandHasAPositiveSpreadThatWidensWithSize() {
        LadderBuilder ladder = new LadderBuilder();
        ladder.build(108_500, 2);

        long previousSpread = 0;
        for (int band = 0; band < ladder.bandCount(); band++) {
            long spread = ladder.ask(band) - ladder.bid(band);
            assertTrue(spread > previousSpread, "band " + band);
            previousSpread = spread;
        }
    }

    private static long[] walk(PriceModel model) {
        return IntStream.range(0, 1_000).mapToLong(i -> model.nextMid(0)).toArray();
    }
}
