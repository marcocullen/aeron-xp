package org.starquake.feed;

/** What {@link QuoteCleanser#check} thinks of a quote. */
public enum CleanseResult {
    OK,
    BAD_SIZE,
    BAD_PRICE,
    CROSSED,
    SPIKE
}
