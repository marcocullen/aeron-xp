package org.starquake.observe;

import org.HdrHistogram.Histogram;

import java.util.Map;

/**
 * What one process saw in one second.
 *
 * @param runId       random, new each time the process starts
 * @param lostRecords since the process started
 * @param counters    totals since the process started, by label
 * @param stages      this second only. A stage with no samples is missing.
 */
record ProcessReport(String process, ProcessKind kind, long runId, long lostRecords, Map<String, Long> counters,
                     Map<Stage, Histogram> stages) {
}
