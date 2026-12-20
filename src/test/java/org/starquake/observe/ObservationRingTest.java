package org.starquake.observe;

import com.sun.management.ThreadMXBean;
import org.junit.jupiter.api.Test;

import java.lang.management.ManagementFactory;
import java.util.EnumMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ObservationRingTest {
    private final Map<Stage, Long> recorded = new EnumMap<>(Stage.class);
    private final ObservationRing ring = new ObservationRing(1024, recorded::put);

    @Test
    void timesEveryStageOfTheFeedHandler() {
        ring.onQuoteSent(1_000, 1_500, 1_510, 1_530, 1_570);

        assertEquals(1, ring.drain(10));
        assertEquals(Map.of(Stage.VENDOR_HOP, 500L, Stage.MAP, 10L, Stage.CLEANSE, 20L, Stage.FEED_PUBLISH, 40L,
                Stage.FEED_TOTAL, 70L), recorded);
    }

    @Test
    void timesEveryStageOfTheEngine() {
        ring.onQuoteStored(1_000, 1_300, 1_302);
        ring.onBookBuilt(1_302, 1_310, 1_326);
        ring.onPriceSent(900, 400, EngineObserver.NOT_HELD, 1_326, 1_358, 1_422);

        assertEquals(3, ring.drain(10));
        assertEquals(Map.of(Stage.ENGINE_HOP, 300L, Stage.STORE, 2L,
                Stage.DIRTY_WAIT, 8L, Stage.AGGREGATE, 16L, Stage.PRICE, 32L, Stage.CLIENT_PUBLISH, 64L,
                Stage.TICK_TO_QUOTE, 522L, Stage.QUOTE_AGE, 1_022L), recorded);
    }

    @Test
    void aHeldPriceCountsAsHeldAndNotAsSlow() {
        ring.onPriceSent(900, 400, 1_000, 6_000, 6_032, 6_096);

        assertEquals(1, ring.drain(10));
        assertEquals(Map.of(Stage.THROTTLE_HOLD, 5_000L, Stage.PRICE, 32L, Stage.CLIENT_PUBLISH, 64L,
                Stage.QUOTE_AGE, 5_696L), recorded);
    }

    @Test
    void timesEveryStageOfAnRfqInstance() {
        ring.onPriceStored(1_000, 1_300);
        ring.onAnswerSent(1_300, 5_000, 5_070);
        assertEquals(2, ring.drain(10));
        assertEquals(ProcessKind.RFQ.stages, recorded.keySet());
        assertEquals(Map.of(Stage.RFQ_HOP, 300L, Stage.RFQ_SHELF, 3_700L, Stage.RFQ_ANSWER, 70L), recorded);

        recorded.clear();
        ring.onAnswerSent(RfqObserver.NO_PRICE, 5_000, 5_070);
        ring.drain(10);
        assertEquals(Map.of(Stage.RFQ_ANSWER, 70L), recorded, "without a price nothing was on the shelf");
    }

    @Test
    void dropsAndCountsWhenFullAndWorksAgainOnceDrained() {
        // 40 bytes of times and 8 of header, so 21 records fit in 1024 bytes.
        for (int i = 0; i < 100; i++) {
            ring.onQuoteSent(0, 0, 0, 0, i);
        }
        assertEquals(79, ring.lost());
        assertEquals(21, ring.drain(100));
        assertEquals(20, recorded.get(Stage.FEED_TOTAL), "the oldest are kept");

        ring.onQuoteSent(0, 0, 0, 0, 500);
        // The first call only gets to the end of the buffer, and this record is at its start again.
        ring.drain(100);
        ring.drain(100);
        assertEquals(500, recorded.get(Stage.FEED_TOTAL));
        assertEquals(79, ring.lost());
    }

    @Test
    void aPauseOfHalfASecondInABusyMarketLosesNothing() {
        ObservationRing real = new ObservationRing(Observations.RING_CAPACITY, (stage, nanos) -> { });
        for (int tick = 0; tick < 100_000; tick++) {
            real.onQuoteStored(1, 2, 3);
            real.onBookBuilt(1, 2, 3);
            if (tick % 10 == 0) {
                real.onPriceSent(1, 2, 3, 4, 5, 6);
            }
        }
        assertEquals(0, real.lost());
    }

    @Test
    void allocatesNothingForTheCriticalThreadFullOrNot() {
        ObservationRing quiet = new ObservationRing(1024, (stage, nanos) -> { });
        ThreadMXBean threads = (ThreadMXBean) ManagementFactory.getThreadMXBean();
        int iterations = 50_000;

        fillAndDrain(quiet, iterations);
        long before = threads.getCurrentThreadAllocatedBytes();
        fillAndDrain(quiet, iterations);
        long allocated = threads.getCurrentThreadAllocatedBytes() - before;

        assertTrue(quiet.lost() > 0);
        assertTrue(allocated < iterations, "allocated " + allocated + " bytes");
    }

    private static void fillAndDrain(ObservationRing ring, int times) {
        for (int i = 0; i < times; i++) {
            ring.onQuoteSent(1, 2, 3, 4, 5);
            ring.onQuoteStored(1, 2, 3);
            ring.onBookBuilt(1, 2, 3);
            ring.onPriceSent(1, 2, 3, 4, 5, 6);
            ring.onPriceStored(1, 2);
            ring.onAnswerSent(1, 2, 3);
            if (i % 50 == 0) {
                ring.drain(1_000);
            }
        }
    }
}
