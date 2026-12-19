package org.starquake.vendor;

import org.junit.jupiter.api.Test;

import java.util.SplittableRandom;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class TickPacerTest {
    private static final long RATE = 200_000;
    private static final long MILLI = TimeUnit.MILLISECONDS.toNanos(1);

    @Test
    void everyCycleEndsOnTheAverage() {
        // 133,333 does not divide a second evenly, so a rounded interval would drift.
        for (long rate : new long[]{1_000, 133_333, RATE}) {
            TickPacer pacer = pacer(rate);
            long taken = 0;
            for (int cycle = 1; cycle <= 500; cycle++) {
                pacer.advanceTo(cycle * TickPacer.CYCLE_NANOS - 7 * MILLI);
                taken += takeAll(pacer);
                pacer.advanceTo(cycle * TickPacer.CYCLE_NANOS);
                taken += takeAll(pacer);
                assertEquals(rate * cycle * TickPacer.CYCLE_NANOS / TimeUnit.SECONDS.toNanos(1), taken);
            }
        }
    }

    @Test
    void everyCycleHasABurstAndIsQuieterOutsideIt() {
        TickPacer pacer = pacer(RATE);
        // A tenth of a millisecond at a time, 20 ticks on average.
        int slots = 200;
        for (int cycle = 0; cycle < 500; cycle++) {
            int busy = 0;
            int quiet = 0;
            for (int slot = 1; slot <= slots; slot++) {
                pacer.advanceTo(cycle * TickPacer.CYCLE_NANOS + slot * MILLI / 10);
                long ticks = takeAll(pacer);
                assertTrue(ticks <= 20 * TickPacer.BURST_FACTOR + 1, "too fast: " + ticks);
                busy += ticks >= 20 * TickPacer.BURST_FACTOR - 1 ? 1 : 0;
                quiet += ticks < 20 ? 1 : 0;
            }
            // Up to two slots are only partly in the burst.
            assertTrue(busy >= 8 && busy <= 40, "burst of " + busy + " slots");
            assertTrue(quiet >= slots - busy - 2, "quiet in " + quiet + " slots");
        }
    }

    @Test
    void owesNoMoreThanASecondWhenTheTicksAreNotTaken() {
        TickPacer pacer = pacer(RATE);
        pacer.advanceTo(TimeUnit.SECONDS.toNanos(60));

        assertEquals(RATE, takeAll(pacer));
    }

    @Test
    void aSlowFeedStillTicks() {
        TickPacer pacer = pacer(1);
        pacer.advanceTo(TimeUnit.SECONDS.toNanos(1));

        assertEquals(1, takeAll(pacer));
        assertThrows(IllegalArgumentException.class, () -> pacer(0));
    }

    private static TickPacer pacer(long rate) {
        return new TickPacer(new SplittableRandom(1), rate);
    }

    private static long takeAll(TickPacer pacer) {
        long taken = 0;
        while (pacer.take()) {
            taken++;
        }
        return taken;
    }
}
