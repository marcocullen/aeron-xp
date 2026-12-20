package org.starquake.rfqload;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.starquake.rfq.PriceJourney;

import java.util.SplittableRandom;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

class TimesTest {
    @Test
    void percentilesOfKnownTimes() throws Exception {
        Times times = new Times();
        for (int micros = 1; micros <= 10_000; micros++) {
            times.record(micros * 1_000L);
        }
        JsonNode json = new ObjectMapper().readTree(times.toJson());
        assertEquals(10_000, json.get("count").asLong());
        assertEquals(5_000_000, json.get("p50").asLong(), 5_000);
        assertEquals(9_900_000, json.get("p99").asLong(), 9_900);
        assertEquals(9_990_000, json.get("p999").asLong(), 9_990);
        assertEquals(10_000_000, json.get("max").asLong(), 10_000);
    }

    @Test
    void whatDoesNotFitIsStillCounted() {
        Times times = new Times();
        assertEquals(0, times.percentile(99));
        times.record(-5);
        times.record(Long.MAX_VALUE);
        assertEquals(2, times.histogram.getTotalCount());
        assertEquals(0, times.percentile(50));
        assertEquals(60e9, times.max(), 60e6);
    }

    @Test
    void theWaitsAreApartAndTheAnswerShownIsTheMedianOne() {
        JourneyTimes journeys = new JourneyTimes(new SplittableRandom(1));
        assertNull(journeys.typical());
        PriceJourney journey = new PriceJourney();
        for (int i = 1; i <= 100_001; i++) {
            // 6 us of work, and waits that differ. The order is not that of their size.
            long wait = (i * 7_919L % 100_001 + 1) * 1_000;
            journey.marketToEngineNanos = 1_000;
            journey.pricingNanos = 1_000;
            journey.throttleNanos = wait / 4;
            journey.toServiceNanos = 1_000;
            journey.shelfNanos = wait - wait / 4;
            journey.answeringNanos = 1_000;
            journey.flightNanos = 2_000;
            journeys.record(journey);
        }
        assertEquals(50_006_000, journeys.whole.percentile(50), 60_000);
        assertEquals(6_000, journeys.withoutWaits.percentile(99.9), 10);
        // One in a hundred is kept, so the nearest is within a few hundredths of a percent of all.
        assertEquals(50_006_000, journeys.typical().wholeNanos(), 500_000);
        assertEquals(6_000, journeys.typical().withoutWaitsNanos());
    }
}
