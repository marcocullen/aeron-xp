package org.starquake.engine;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ReleaseTimesTest {
    private final ReleaseTimes releases = new ReleaseTimes(3);

    @Test
    void givesTheSlotThatIsMostOverdue() {
        assertEquals(ReleaseTimes.NONE, releases.mostOverdue(0));
        releases.schedule(0, 120);
        releases.schedule(2, 110);

        assertEquals(ReleaseTimes.NONE, releases.mostOverdue(109));
        assertEquals(2, releases.mostOverdue(110));
        assertEquals(2, releases.mostOverdue(500));
        assertFalse(releases.isDue(0, 119));
        assertTrue(releases.isDue(0, 120));

        releases.cancel(2);
        assertEquals(0, releases.mostOverdue(500));
        assertFalse(releases.isDue(2, 500));
    }

    @Test
    void schedulingByATimeNeverMakesItLater() {
        releases.scheduleBy(1, 100);
        releases.scheduleBy(1, 150);
        assertEquals(100, releases.time(1));
        releases.scheduleBy(1, 50);
        assertEquals(50, releases.time(1));
        releases.schedule(1, 150);
        assertEquals(150, releases.time(1));
    }

    @Test
    void theClockMayWrap() {
        releases.schedule(0, Long.MAX_VALUE);
        releases.schedule(1, Long.MAX_VALUE + 10);

        assertEquals(ReleaseTimes.NONE, releases.mostOverdue(Long.MAX_VALUE - 1));
        assertEquals(0, releases.mostOverdue(Long.MAX_VALUE + 5));
        releases.cancel(0);
        assertEquals(1, releases.mostOverdue(Long.MAX_VALUE + 10));
    }
}
