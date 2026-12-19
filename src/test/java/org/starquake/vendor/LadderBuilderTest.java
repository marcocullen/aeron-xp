package org.starquake.vendor;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class LadderBuilderTest {
    private final LadderBuilder ladder = new LadderBuilder();

    @Test
    void everyBandIsWiderThanTheOneBefore() {
        ladder.build(108_500_400, 2_000);

        long previousSpread = 0;
        for (int band = 0; band < ladder.bandCount(); band++) {
            long spread = ladder.ask(band) - ladder.bid(band);
            assertTrue(spread > previousSpread, "band " + band);
            previousSpread = spread;
        }
    }

    @Test
    void roundsAwayFromTheMid() {
        ladder.build(108_500_400, 2_000);

        assertEquals(108_498, ladder.bid(0));
        assertEquals(108_503, ladder.ask(0));
    }

    @Test
    void doesNotWidenAPriceThatIsAlreadyWholeTicks() {
        ladder.build(108_500_000, 2_000);

        assertEquals(108_498, ladder.bid(0));
        assertEquals(108_502, ladder.ask(0));
    }
}
