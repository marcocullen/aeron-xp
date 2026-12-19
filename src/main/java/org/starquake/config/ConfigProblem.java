package org.starquake.config;

/** Which value of a {@link TierConfig} is outside its limits. */
public enum ConfigProblem {
    NONE("", ""),
    MARKUP("markupTicks", "Markup must be 0 to " + TierConfig.MAX_MARKUP_TICKS + " ticks"),
    MIN_SPREAD("minSpreadTicks", "Minimum spread must be 0 to " + TierConfig.MAX_SPREAD_TICKS + " ticks"),
    MAX_SPREAD("maxSpreadTicks", "Maximum spread must be at least 1 and the minimum spread, and at most "
            + TierConfig.MAX_SPREAD_TICKS + " ticks"),
    SKEW("skewTicks", "Skew must be within " + TierConfig.MAX_SKEW_TICKS + " ticks either way"),
    INTERVAL("intervalMicros", "Interval must be 0 to " + TierConfig.MAX_INTERVAL_MICROS + " microseconds"),
    BREAKOUT("breakoutMilliBps", "Breakout must be 0 to " + TierConfig.MAX_BREAKOUT_MILLI_BPS
            + " thousandths of a basis point"),
    BREAKOUT_FLOOR("breakoutFloorMicros", "Breakout floor must be 0 up to the interval"),
    MAX_VOLUME("maxVolume", "Largest size must be at least the smallest band, and at most " + TierConfig.MAX_VOLUME);

    /** The field's name in the HTTP API. */
    public final String field;
    /** For people. */
    public final String text;

    ConfigProblem(String field, String text) {
        this.field = field;
        this.text = text;
    }
}
