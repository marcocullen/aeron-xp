package org.starquake.control;

import org.starquake.config.TierConfig;
import org.starquake.refdata.ClientTier;
import org.starquake.refdata.PairRegistry;

/** What a pair and tier is set to before anybody has changed it. The table is in docs/CONTROL.md. */
final class StartingConfigs {
    private static final long MAX_VOLUME = 25_000_000;

    private StartingConfigs() {
    }

    static TierConfig of(PairRegistry pairs, int pairId, ClientTier tier, long revision) {
        TierConfig config = switch (tier) {
            case HOUSE -> config(0, 5_000, 250_000, 0, 0, 0, 0, 0, 0);
            case PLATINUM -> config(2, 500, 5_000, 50, 1_000, 0, 1, 2, 4);
            case GOLD -> config(5, 500, 10_000, 100, 2_000, 2, 3, 5, 8);
            case SILVER -> config(10, 500, 25_000, 200, 5_000, 6, 8, 11, 16);
            case BRONZE -> config(25, 500, 100_000, 500, 20_000, 15, 19, 25, 35);
        };
        if (!pairs.symbol(pairId).contains("USD")) {
            // The market itself is wider there.
            config.minSpreadTicks *= 2;
            for (int band = 0; band < config.markupTicks.length; band++) {
                config.markupTicks[band] *= 2;
            }
        }
        config.pairId = pairId;
        config.tierId = tier.id;
        config.revision = revision;
        return config;
    }

    private static TierConfig config(int minSpreadTicks, int maxSpreadTicks, int intervalMicros, int breakoutMilliBps,
                                     int breakoutFloorMicros, int... markupTicks) {
        TierConfig config = new TierConfig();
        config.enabled = true;
        config.minSpreadTicks = minSpreadTicks;
        config.maxSpreadTicks = maxSpreadTicks;
        config.intervalMicros = intervalMicros;
        config.breakoutMilliBps = breakoutMilliBps;
        config.breakoutFloorMicros = breakoutFloorMicros;
        System.arraycopy(markupTicks, 0, config.markupTicks, 0, config.markupTicks.length);
        config.maxVolume = MAX_VOLUME;
        return config;
    }
}
