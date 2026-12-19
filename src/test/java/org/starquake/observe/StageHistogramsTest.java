package org.starquake.observe;

import org.HdrHistogram.Histogram;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

class StageHistogramsTest {
    @Test
    void clampsWhatDoesNotFit() {
        Histogram histogram = Reports.histogram(-5, Long.MIN_VALUE, 42, Long.MAX_VALUE);

        assertEquals(4, histogram.getTotalCount());
        assertEquals(2, histogram.getCountAtValue(0));
        assertEquals(1, histogram.getCountAtValue(42));
        assertEquals(1, histogram.getCountAtValue(StageHistograms.HIGHEST_NANOS));
    }
}
