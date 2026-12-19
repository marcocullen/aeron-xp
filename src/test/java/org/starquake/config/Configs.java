package org.starquake.config;

/** Configurations for tests. */
public final class Configs {
    private Configs() {
    }

    /** One with every value within its limits. */
    public static TierConfig config(int pairId, int tierId, long revision, int skewTicks) {
        TierConfig config = new TierConfig();
        config.pairId = pairId;
        config.tierId = tierId;
        config.revision = revision;
        config.enabled = true;
        config.markupTicks[3] = 4;
        config.minSpreadTicks = 2;
        config.maxSpreadTicks = 500;
        config.skewTicks = skewTicks;
        config.intervalMicros = 5_000;
        config.breakoutMilliBps = 50;
        config.breakoutFloorMicros = 1_000;
        config.maxVolume = 25_000_000;
        return config;
    }
}
