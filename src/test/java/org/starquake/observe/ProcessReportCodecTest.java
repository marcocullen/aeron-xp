package org.starquake.observe;

import org.HdrHistogram.Histogram;
import org.agrona.ExpandableArrayBuffer;
import org.junit.jupiter.api.Test;

import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ProcessReportCodecTest {
    private final ProcessReportCodec codec = new ProcessReportCodec();
    private final ExpandableArrayBuffer buffer = new ExpandableArrayBuffer();

    @Test
    void readsBackWhatItWrote() {
        ProcessReport report = new ProcessReport("engine-1", ProcessKind.ENGINE, -42, 7,
                Map.of("received", 12L, "conflated", 3L),
                Map.of(Stage.PRICE, Reports.histogram(42, 42, 5_000),
                        Stage.QUOTE_AGE, Reports.histogram(StageHistograms.HIGHEST_NANOS)));

        codec.encode(report, buffer);

        assertEquals(report, codec.decode(buffer, 0));
    }

    @Test
    void readsBackAReportOfNothing() {
        ProcessReport report = new ProcessReport("", ProcessKind.FEED_HANDLER, 1, 0, Map.of(), Map.of());
        codec.encode(report, buffer);
        assertEquals(report, codec.decode(buffer, 0));
    }

    /** Aeron's limit is 2 MB with the default term length, and the report must fit under it at any load. */
    @Test
    void aVeryBusySecondStaysFarBelowTheLargestMessage() {
        Random random = new Random(1);
        long[] nanos = random.doubles(500_000).mapToLong(x -> (long) Math.exp(x * 24)).toArray();
        var histogram = Reports.histogram(nanos);
        var stages = new EnumMap<Stage, Histogram>(Stage.class);
        List.of(Stage.values()).forEach(stage -> stages.put(stage, histogram));

        int length = codec.encode(new ProcessReport("engine-1", ProcessKind.ENGINE, 1, 0, Map.of(), stages), buffer);

        assertTrue(length < 1024 * 1024, "length " + length);
    }

    @Test
    void refusesAMessageOfAnotherSchema() {
        codec.encode(Reports.feed("feed-handler-1", 1), buffer);
        buffer.putShort(4, (short) 1);
        assertThrows(IllegalArgumentException.class, () -> codec.decode(buffer, 0));
    }
}
