package org.starquake.config;

/**
 * What the desk has set for one client on top of its tier's price, for all pairs or for one. Mutable and pre-allocated. A
 * tick is the pair's smallest price step, a tenth of a pip.
 */
public final class Overlay {
    public static final int MIN_MARKUP_TICKS = -50;
    public static final int MAX_MARKUP_TICKS = 200;
    public static final int MAX_SKEW_TICKS = 100;
    public static final int MIN_SPREAD_TICKS = 1;
    public static final int MAX_SPREAD_TICKS = 5_000;

    /** Off: no price for this client. */
    public boolean enabled;
    /** Added to each side. Negative is a discount. */
    public int markupTicks;
    /** Added to both sides: positive moves the whole price up. */
    public int skewTicks;
    /** Bid to ask, after the two above. A tighter price is widened evenly, rounding away from the middle. */
    public int minSpreadTicks;
    /** Larger requests get no price. In base currency. */
    public long maxAmount;

    public void copyFrom(Overlay other) {
        enabled = other.enabled;
        markupTicks = other.markupTicks;
        skewTicks = other.skewTicks;
        minSpreadTicks = other.minSpreadTicks;
        maxAmount = other.maxAmount;
    }

    /** The first value outside its limits. */
    public OverlayProblem check() {
        if (markupTicks < MIN_MARKUP_TICKS || markupTicks > MAX_MARKUP_TICKS) {
            return OverlayProblem.MARKUP;
        }
        if (skewTicks < -MAX_SKEW_TICKS || skewTicks > MAX_SKEW_TICKS) {
            return OverlayProblem.SKEW;
        }
        if (minSpreadTicks < MIN_SPREAD_TICKS || minSpreadTicks > MAX_SPREAD_TICKS) {
            return OverlayProblem.MIN_SPREAD;
        }
        return maxAmount <= 0 ? OverlayProblem.MAX_AMOUNT : OverlayProblem.NONE;
    }
}
