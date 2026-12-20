package org.starquake.rfqload;

import org.junit.jupiter.api.Test;

import java.util.SplittableRandom;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class TimetableTest {
    private static final long SECOND = 1_000_000_000L;

    @Test
    void exactlyThatManyAreDueInOrderSpreadOverTheWholeTime() {
        Timetable timetable = new Timetable(new SplittableRandom(1));
        // Also when the clock's numbers pass the largest one on the way.
        long start = Long.MAX_VALUE - SECOND;
        timetable.start(start, 100_000, 10 * SECOND);
        int[] inSecond = new int[10];
        long previous = start;
        int close = 0;
        while (timetable.hasNext()) {
            long due = timetable.nextDue();
            assertTrue(due - previous >= 0 && due - start <= 10 * SECOND);
            close += due - previous < 10_000 ? 1 : 0;
            inSecond[(int) Math.min(9, (due - start) / SECOND)]++;
            previous = due;
            timetable.take();
        }
        int sum = 0;
        for (int count : inSecond) {
            assertEquals(10_000, count, 400);
            sum += count;
        }
        assertEquals(100_000, sum);
        // The mean gap is 100 us. With gaps as of independent clients one in ten is under 10 us.
        assertEquals(9_500, close, 500);
    }

    @Test
    void theSameSeedGivesTheSameTimes() {
        Timetable one = new Timetable(new SplittableRandom(5));
        Timetable two = new Timetable(new SplittableRandom(5));
        one.start(0, 100, SECOND);
        two.start(0, 100, SECOND);
        while (one.hasNext()) {
            assertEquals(one.nextDue(), two.nextDue());
            one.take();
            two.take();
        }
    }
}
