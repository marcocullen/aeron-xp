package org.starquake.observe;

import org.HdrHistogram.Histogram;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.stream.LongStream;

import static org.junit.jupiter.api.Assertions.assertEquals;

class ProcessHistoriesTest {
    private static final long SECOND = TimeUnit.SECONDS.toNanos(1);
    private static final Stage TOTAL = Stage.FEED_TOTAL;

    private final ProcessHistories histories = new ProcessHistories();

    @Test
    void slidesItsWindows() {
        // Second n brings n samples.
        for (int second = 1; second <= 12; second++) {
            histories.add(Reports.feed("feed-handler-1", 1, LongStream.range(0, second).toArray()), second * SECOND);
        }
        ProcessHistory history = only();
        long now = 12 * SECOND + SECOND / 2;

        assertEquals(12, history.lastSecond(TOTAL, now).getTotalCount());
        assertEquals(75, history.lastTenSeconds(TOTAL, now).getTotalCount(), "3 to 12");
        assertEquals(78, history.sinceStart(TOTAL).getTotalCount());
    }

    @Test
    void mergesHistogramsAndDoesNotAveragePercentiles() {
        // A busy second of 99 fast quotes, and a quiet one of a single slow quote.
        histories.add(Reports.feed("feed-handler-1", 1, LongStream.generate(() -> 100).limit(99).toArray()), SECOND);
        histories.add(Reports.feed("feed-handler-1", 1, 2_000), 2 * SECOND);

        Histogram merged = only().lastTenSeconds(TOTAL, 2 * SECOND);

        assertEquals(100, merged.getValueAtPercentile(99), "the average of the two would be 1050");
        assertEquals(2_000, merged.getMaxValue());
        assertEquals(100, only().sinceStart(TOTAL).getValueAtPercentile(99));
    }

    @Test
    void aSilentProcessFadesFromTheWindowsButNotFromSinceStart() {
        histories.add(Reports.feed("feed-handler-1", 1, 100), 0);

        assertEquals(1, only().lastSecond(TOTAL, SECOND + SECOND / 2).getTotalCount(), "one late report is normal");
        assertEquals(0, only().lastSecond(TOTAL, 2 * SECOND).getTotalCount());
        assertEquals(1, only().lastTenSeconds(TOTAL, 9 * SECOND).getTotalCount());
        assertEquals(0, only().lastTenSeconds(TOTAL, 10 * SECOND).getTotalCount());
        assertEquals(1, only().sinceStart(TOTAL).getTotalCount());
        assertEquals(10 * SECOND, only().silentNanos(10 * SECOND));
    }

    @Test
    void startsAgainWhenAProcessRestarts() {
        histories.add(Reports.feed("feed-handler-1", 1, 100, 100), 0);
        histories.add(Reports.feed("feed-handler-2", 7, 300), 0);
        histories.add(Reports.feed("feed-handler-1", 2, 200), SECOND);
        // From the first run, arriving late.
        histories.add(Reports.feed("feed-handler-1", 1, 900), SECOND);

        ProcessHistory restarted = histories.inOrder().getFirst();
        assertEquals(2, restarted.latest().runId());
        assertEquals(1, restarted.sinceStart(TOTAL).getTotalCount());
        assertEquals(200, restarted.sinceStart(TOTAL).getMaxValue());
        assertEquals(1, restarted.lastTenSeconds(TOTAL, SECOND).getTotalCount());
        assertEquals(1, histories.inOrder().getLast().sinceStart(TOTAL).getTotalCount(), "the other is untouched");
    }

    @Test
    void ordersProcessesAlongThePipeline() {
        histories.add(new ProcessReport("a-engine", ProcessKind.ENGINE, 1, 0, Map.of(), Map.of()), 0);
        histories.add(Reports.feed("feed-handler-2", 1), 0);
        histories.add(Reports.feed("feed-handler-1", 1), 0);

        assertEquals(List.of("feed-handler-1", "feed-handler-2", "a-engine"),
                histories.inOrder().stream().map(history -> history.latest().process()).toList());
    }

    private ProcessHistory only() {
        assertEquals(1, histories.inOrder().size());
        return histories.inOrder().getFirst();
    }
}
