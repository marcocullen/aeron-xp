package org.starquake.observe;

import java.util.EnumSet;
import java.util.Set;

/** What a process is, and so which stages it times. The ids go on the wire, so never reuse or change one. */
public enum ProcessKind {
    FEED_HANDLER(1, "feed-handler", EnumSet.range(Stage.VENDOR_HOP, Stage.FEED_TOTAL), Stage.FEED_TOTAL),
    ENGINE(2, "engine", EnumSet.range(Stage.ENGINE_HOP, Stage.QUOTE_AGE), Stage.TICK_TO_QUOTE),
    RFQ(3, "rfq", EnumSet.range(Stage.RFQ_HOP, Stage.RFQ_ANSWER), Stage.RFQ_ANSWER);

    final int id;
    /** The name in the JSON. */
    final String key;
    final Set<Stage> stages;
    /** The stage that sums up the process, for its console. */
    final Stage headline;

    ProcessKind(int id, String key, Set<Stage> stages, Stage headline) {
        this.id = id;
        this.key = key;
        this.stages = stages;
        this.headline = headline;
    }
}
