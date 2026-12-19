package org.starquake.feed;

/** Why {@link VendorMapper#map} accepted or rejected a tick. */
public enum MapResult {
    OK,
    UNKNOWN_SYMBOL,
    UNKNOWN_LP,
    BAD_PRICE,
    TOO_MANY_BANDS
}
