package org.starquake.observe;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** Every process heard so far, by name. Not thread safe. */
final class ProcessHistories {
    private final Map<String, ProcessHistory> histories = new HashMap<>();
    /** By process name: the run that the current one replaced. */
    private final Map<String, Long> replacedRuns = new HashMap<>();

    void add(ProcessReport report, long now) {
        String process = report.process();
        ProcessHistory history = histories.get(process);
        if (history != null && history.latest().runId() == report.runId()) {
            history.add(report, now);
            return;
        }
        if (Long.valueOf(report.runId()).equals(replacedRuns.get(process))) {
            // A late message from before the restart. It must not take the place of the new run.
            return;
        }
        if (history != null) {
            replacedRuns.put(process, history.latest().runId());
        }
        // New, or restarted: its counters start from 0 again, so its histograms do too.
        histories.put(process, new ProcessHistory(report, now));
    }

    /** In pipeline order: the feed handlers, then the engines. */
    List<ProcessHistory> inOrder() {
        List<ProcessHistory> ordered = new ArrayList<>(histories.values());
        ordered.sort(Comparator.comparing((ProcessHistory history) -> history.latest().kind())
                .thenComparing(history -> history.latest().process()));
        return ordered;
    }
}
