package org.starquake.config;

import org.starquake.refdata.StandardBands;

/**
 * What the desk has set for one pair and tier. Mutable and pre-allocated. A tick is the pair's smallest price step, a
 * tenth of a pip.
 */
public final class TierConfig {
    public static final int MAX_MARKUP_TICKS = 200;
    public static final int MAX_SKEW_TICKS = 100;
    public static final int MAX_SPREAD_TICKS = 5_000;
    public static final int MAX_INTERVAL_MICROS = 60_000_000;
    public static final int MAX_BREAKOUT_MILLI_BPS = 100_000;
    public static final long MAX_VOLUME = 1_000_000_000;

    public int pairId;
    /** {@link org.starquake.refdata.ClientTier#id}. */
    public int tierId;
    /** Higher is newer. */
    public long revision;

    /** Off means the tier is sent quotes with no bands, which tell it to stop. */
    public boolean enabled;
    /** Added to each side, per standard band. */
    public final int[] markupTicks = new int[StandardBands.COUNT];
    /** Bid to ask. Widens a price that would be tighter. */
    public int minSpreadTicks;
    /** Bid to ask, before rounding. A band that would be wider is not shown. */
    public int maxSpreadTicks;
    /** Added to both sides: positive moves the whole price up. */
    public int skewTicks;

    /** At most one price in this time, unless the mid breaks out. 0 sends every change. */
    public int intervalMicros;
    /** How far the mid must move from the last price sent to skip the wait, in thousandths of a basis point. 0 is never. */
    public int breakoutMilliBps;
    /** A breakout never comes sooner than this after the last price, or a fast market would switch the throttle off. */
    public int breakoutFloorMicros;

    /** Larger bands are not shown. */
    public long maxVolume;

    public void copyFrom(TierConfig other) {
        pairId = other.pairId;
        tierId = other.tierId;
        revision = other.revision;
        enabled = other.enabled;
        System.arraycopy(other.markupTicks, 0, markupTicks, 0, markupTicks.length);
        minSpreadTicks = other.minSpreadTicks;
        maxSpreadTicks = other.maxSpreadTicks;
        skewTicks = other.skewTicks;
        intervalMicros = other.intervalMicros;
        breakoutMilliBps = other.breakoutMilliBps;
        breakoutFloorMicros = other.breakoutFloorMicros;
        maxVolume = other.maxVolume;
    }

    /**
     * The first value outside its hard limits. The control service asks before it accepts a change, and the engine again
     * before it applies one. Whether the pair and tier exist is for the caller to check.
     */
    public ConfigProblem check() {
        for (int markup : markupTicks) {
            if (outside(markup, 0, MAX_MARKUP_TICKS)) {
                return ConfigProblem.MARKUP;
            }
        }
        if (outside(minSpreadTicks, 0, MAX_SPREAD_TICKS)) {
            return ConfigProblem.MIN_SPREAD;
        }
        if (outside(maxSpreadTicks, Math.max(1, minSpreadTicks), MAX_SPREAD_TICKS)) {
            return ConfigProblem.MAX_SPREAD;
        }
        if (outside(skewTicks, -MAX_SKEW_TICKS, MAX_SKEW_TICKS)) {
            return ConfigProblem.SKEW;
        }
        if (outside(intervalMicros, 0, MAX_INTERVAL_MICROS)) {
            return ConfigProblem.INTERVAL;
        }
        if (outside(breakoutMilliBps, 0, MAX_BREAKOUT_MILLI_BPS)) {
            return ConfigProblem.BREAKOUT;
        }
        if (outside(breakoutFloorMicros, 0, intervalMicros)) {
            return ConfigProblem.BREAKOUT_FLOOR;
        }
        if (maxVolume < StandardBands.volume(0) || maxVolume > MAX_VOLUME) {
            return ConfigProblem.MAX_VOLUME;
        }
        return ConfigProblem.NONE;
    }

    private static boolean outside(int value, int lowest, int highest) {
        return value < lowest || value > highest;
    }
}
