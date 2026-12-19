package org.starquake.observe;

import org.HdrHistogram.Histogram;
import org.HdrHistogram.HistogramIterationValue;

import java.util.Arrays;
import java.util.List;
import java.util.StringJoiner;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

/**
 * The message to the dashboard, described in docs/OBSERVATION.md. Written by hand, on one line as server-sent events need:
 * one fixed shape is not worth a library.
 */
final class SnapshotJson {
    /** From 32 ns to about 1 s, four to each doubling, so every bucket is as wide as the next on a logarithmic axis. */
    static final long[] BUCKET_UPPER_NANOS = bucketBounds();

    private SnapshotJson() {
    }

    private static long[] bucketBounds() {
        long[] bounds = new long[101];
        for (int i = 0; i < bounds.length; i++) {
            bounds[i] = Math.round(32 * Math.pow(2, i / 4.0));
        }
        return bounds;
    }

    /**
     * @param timeMillis the time of day, for people
     * @param now        on the clock that the reports' arrivals were timed with
     */
    static String write(List<ProcessHistory> processes, long timeMillis, long now) {
        StringJoiner processList = new StringJoiner(",", "[", "]");
        StringJoiner stageList = new StringJoiner(",", "[", "]");
        for (ProcessHistory history : processes) {
            processList.add(process(history, now));
            for (Stage stage : history.latest().kind().stages) {
                stageList.add(stage(history, stage, now));
            }
        }
        return "{\"time\":" + timeMillis
                + ",\"bucketUpperNanos\":" + array(BUCKET_UPPER_NANOS)
                + ",\"processes\":" + processList
                + ",\"stages\":" + stageList + "}";
    }

    private static String process(ProcessHistory history, long now) {
        ProcessReport latest = history.latest();
        String counters = latest.counters().entrySet().stream()
                .map(counter -> quoted(counter.getKey()) + ":" + counter.getValue())
                .collect(Collectors.joining(",", "{", "}"));
        return "{\"name\":" + quoted(latest.process())
                + ",\"kind\":" + quoted(latest.kind().key)
                + ",\"silentMillis\":" + TimeUnit.NANOSECONDS.toMillis(history.silentNanos(now))
                + ",\"lostRecords\":" + latest.lostRecords()
                + ",\"counters\":" + counters + "}";
    }

    private static String stage(ProcessHistory history, Stage stage, long now) {
        Histogram lastSecond = history.lastSecond(stage, now);
        Histogram sinceStart = history.sinceStart(stage);
        return "{\"process\":" + quoted(history.latest().process())
                + ",\"key\":" + quoted(stage.key)
                + ",\"label\":" + quoted(stage.label)
                + ",\"lastSecond\":{" + figures(lastSecond) + "}"
                + ",\"lastTenSeconds\":{" + figures(history.lastTenSeconds(stage, now)) + "}"
                + ",\"sinceStart\":{" + figures(sinceStart)
                + ",\"p9999\":" + sinceStart.getValueAtPercentile(99.99)
                + ",\"p99999\":" + sinceStart.getValueAtPercentile(99.999) + "}"
                + ",\"buckets\":" + array(buckets(lastSecond)) + "}";
    }

    private static String figures(Histogram histogram) {
        return "\"count\":" + histogram.getTotalCount()
                + ",\"mean\":" + Math.round(histogram.getMean() * 10) / 10.0
                + ",\"p50\":" + histogram.getValueAtPercentile(50)
                + ",\"p90\":" + histogram.getValueAtPercentile(90)
                + ",\"p99\":" + histogram.getValueAtPercentile(99)
                + ",\"p999\":" + histogram.getValueAtPercentile(99.9)
                + ",\"max\":" + histogram.getMaxValue();
    }

    static long[] buckets(Histogram histogram) {
        long[] counts = new long[BUCKET_UPPER_NANOS.length];
        int bucket = 0;
        for (HistogramIterationValue step : histogram.recordedValues()) {
            while (bucket < counts.length - 1 && step.getValueIteratedTo() > BUCKET_UPPER_NANOS[bucket]) {
                bucket++;
            }
            counts[bucket] += step.getCountAddedInThisIterationStep();
        }
        return counts;
    }

    private static String array(long[] values) {
        return Arrays.toString(values).replace(" ", "");
    }

    static String quoted(String text) {
        StringBuilder quoted = new StringBuilder("\"");
        for (char c : text.toCharArray()) {
            if (c == '"' || c == '\\') {
                quoted.append('\\').append(c);
            } else if (c < ' ') {
                quoted.append("\\u%04x".formatted((int) c));
            } else {
                quoted.append(c);
            }
        }
        return quoted.append('"').toString();
    }
}
