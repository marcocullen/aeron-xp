package org.starquake.feed;

/**
 * How far a source may move before we stop believing it.
 *
 * @param maxMoveBps       the furthest a price may be from the source's last good mid, in hundredths of a percent
 * @param quotesToBelieveIt how many quotes in a row must agree on a new price before we accept that the market moved
 */
public record CleanseRules(int maxMoveBps, int quotesToBelieveIt) {
    /** A starting point for liquid pairs, not a calibrated value. */
    public static final CleanseRules DEFAULT = new CleanseRules(50, 3);

    public CleanseRules {
        if (maxMoveBps < 1 || maxMoveBps > QuoteCleanser.BPS) {
            throw new IllegalArgumentException("max move must be 1 to 10,000 bps: " + maxMoveBps);
        }
        if (quotesToBelieveIt < 1) {
            throw new IllegalArgumentException("at least one quote is needed: " + quotesToBelieveIt);
        }
    }
}
