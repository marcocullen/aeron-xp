package org.starquake.observe;

import org.HdrHistogram.Histogram;
import org.agrona.concurrent.UnsafeBuffer;
import org.agrona.concurrent.status.CountersManager;
import org.junit.jupiter.api.Test;
import org.starquake.rfq.ClientCounters;
import org.starquake.rfq.RfqCounters;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SnapshotJsonTest {
    private static final Path SAMPLE = Path.of("dashboard/sample-snapshot.json");

    /** The same processes as in the sample must give the same text, but for the numbers. */
    @Test
    void hasExactlyTheShapeOfTheSample() throws IOException {
        String json = SnapshotJson.write(List.of(
                new ProcessHistory(report("feed-handler-1", ProcessKind.FEED_HANDLER, "received", "published",
                        "withdrawalsPublished", "ticksMissed", "backPressured", "notConnected"), 0),
                new ProcessHistory(report("engine-1", ProcessKind.ENGINE, "received", "accepted", "conflated",
                        "booksTaken", "booksRefused", "sentHouse", "heldHouse", "breakoutsHouse", "sentPlatinum",
                        "heldPlatinum", "breakoutsPlatinum", "sentGold", "heldGold", "breakoutsGold", "sentSilver",
                        "heldSilver", "breakoutsSilver", "sentBronze", "heldBronze", "breakoutsBronze"), 0)), 1, 1);

        assertEquals(withoutNumbers(Files.readString(SAMPLE)), withoutNumbers(json));
    }

    /** The page names the counters of an RFQ instance. So its sample must have exactly those that an instance reports. */
    @Test
    void hasExactlyTheShapeOfTheSampleOfAnRfqInstance() throws IOException {
        CountersManager counters = new CountersManager(new UnsafeBuffer(ByteBuffer.allocateDirect(64 * 1024)),
                new UnsafeBuffer(ByteBuffer.allocateDirect(16 * 1024)));
        counters.newCounter(RfqCounters.DRIVER_WORKING_NANOS);
        new RfqCounters(counters);
        new ClientCounters(counters);
        List<String> labels = new ArrayList<>();
        counters.forEach((id, label) -> labels.add(label));

        String json = SnapshotJson.write(List.of(new ProcessHistory(report("rfq-1", ProcessKind.RFQ,
                labels.toArray(String[]::new)), 0)), 1, 1);

        assertEquals(withoutNumbers(Files.readString(Path.of("dashboard/sample-rfq-instance.json"))), withoutNumbers(json));
    }

    @Test
    void hasTheBucketsOfTheSample() throws IOException {
        String bounds = Arrays.toString(SnapshotJson.BUCKET_UPPER_NANOS);
        assertTrue(Files.readString(SAMPLE).contains("\"bucketUpperNanos\": " + bounds));
    }

    @Test
    void putsEverySampleInOneBucket() {
        long[] buckets = SnapshotJson.buckets(Reports.histogram(0, 32, 33, 38, 39, 1 << 30, 50_000_000_000L));

        assertEquals(2, buckets[0], "a bound belongs to the bucket below it");
        assertEquals(2, buckets[1]);
        assertEquals(1, buckets[2]);
        assertEquals(2, buckets[100], "the last one has no upper limit");
        assertEquals(7, Arrays.stream(buckets).sum());
    }

    @Test
    void aStageWithoutSamplesIsAllZeros() {
        String json = SnapshotJson.write(List.of(new ProcessHistory(Reports.feed("feed-handler-1", 1), 0)), 1, 0);

        String none = "\"count\":0,\"mean\":0.0,\"p50\":0,\"p90\":0,\"p99\":0,\"p999\":0,\"max\":0";
        assertTrue(json.contains("\"key\":\"feed.map\",\"label\":\"Decode and map\",\"lastSecond\":{" + none + "},"
                + "\"lastTenSeconds\":{" + none + "},\"sinceStart\":{" + none + ",\"p9999\":0,\"p99999\":0},"), json);
    }

    @Test
    void saysHowLongAProcessHasBeenSilent() {
        String json = SnapshotJson.write(List.of(new ProcessHistory(Reports.feed("feed-handler-1", 1), 0)), 1,
                1_234_567_890);
        assertTrue(json.contains("\"silentMillis\":1234,"), json);
        assertFalse(json.contains("\n"), "a line break would end the server-sent event");
    }

    @Test
    void escapesText() {
        assertEquals("\"a\\\"b\\\\c\\u000ad\"", SnapshotJson.quoted("a\"b\\c\nd"));
    }

    private static ProcessReport report(String name, ProcessKind kind, String... labels) {
        Map<String, Long> counters = new LinkedHashMap<>();
        for (String label : labels) {
            counters.put(label, 5L);
        }
        Map<Stage, Histogram> stages = new EnumMap<>(Stage.class);
        kind.stages.forEach(stage -> stages.put(stage, Reports.histogram(100, 2_000, 30_000)));
        return new ProcessReport(name, kind, 1, 0, counters, stages);
    }

    private static String withoutNumbers(String json) {
        // Only whole values: the digits in names such as "p999" stay.
        return json.replaceAll("\\s", "").replaceAll("(?<=[:\\[,])-?\\d+(\\.\\d+)?(?=[,\\]}])", "N");
    }
}
