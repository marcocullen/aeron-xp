package org.starquake.rfq;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PriceJourneyTest {
    private final PriceJourney journey = new PriceJourney();

    @Test
    void thePartsAddUpToTheWholeAndTheTwoWaitsAreApart() {
        assertTrue(journey.of(answer(), 1, 10_000));

        assertEquals(10, journey.marketToEngineNanos);
        assertEquals(40, journey.pricingNanos);
        assertEquals(5_000, journey.throttleNanos);
        assertEquals(50, journey.toServiceNanos);
        assertEquals(2_900, journey.shelfNanos);
        assertEquals(20, journey.answeringNanos);
        assertEquals(10_000 - 7_020, journey.flightNanos);
        assertEquals(10_000 - -1_000, journey.wholeNanos());
        assertEquals(journey.wholeNanos() - 5_000 - 2_900, journey.withoutWaitsNanos());
    }

    @Test
    void itSaysNothingIfAnyClockOnTheWayDoesNotCompare() {
        for (int part = 0; part < 3; part++) {
            RfqAnswer answer = answer();
            long[] times = part == 0 ? answer.newestSourceTimeNanos
                    : part == 1 ? answer.newestReceiveTimeNanos : answer.quoteSendTimeNanos;
            times[1] = RfqAnswer.UNKNOWN_TIME;
            assertFalse(journey.of(answer, 1, 10_000));
            assertEquals(0, journey.wholeNanos());
        }
    }

    /** From a vendor's tick at -1,000 to an answer sent at 7,020. Only the second match is filled in. */
    private static RfqAnswer answer() {
        RfqAnswer answer = new RfqAnswer();
        answer.matchCount = 2;
        answer.newestSourceTimeNanos[1] = -1_000;
        answer.newestReceiveTimeNanos[1] = -990;
        answer.heldNanos[1] = 5_000;
        answer.quoteSendTimeNanos[1] = 4_050;
        answer.storeTimeNanos[1] = 4_100;
        answer.startTimeNanos = 7_000;
        answer.sendTimeNanos = 7_020;
        return answer;
    }
}
