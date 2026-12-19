package org.starquake.control;

import com.fasterxml.jackson.annotation.JsonInclude;
import org.starquake.config.TierConfig;

/**
 * A {@link TierConfig} as JSON, with the fields in the order of docs/CONTROL.md.
 *
 * @param revision null, and left out, where it is written next to these values and not among them
 */
record ConfigValues(@JsonInclude(JsonInclude.Include.NON_NULL) Long revision, boolean enabled, int[] markupTicks,
                    int minSpreadTicks, int maxSpreadTicks, int skewTicks, int intervalMicros, int breakoutMilliBps,
                    int breakoutFloorMicros, long maxVolume) {
    static ConfigValues of(TierConfig config) {
        return of(config, config.revision);
    }

    static ConfigValues withoutRevision(TierConfig config) {
        return of(config, null);
    }

    private static ConfigValues of(TierConfig config, Long revision) {
        return new ConfigValues(revision, config.enabled, config.markupTicks, config.minSpreadTicks,
                config.maxSpreadTicks, config.skewTicks, config.intervalMicros, config.breakoutMilliBps,
                config.breakoutFloorMicros, config.maxVolume);
    }
}
