package org.starquake.config;

/** Which value of a {@link ClientRecord} is outside its limits. */
public enum OverlayProblem {
    NONE("", ""),
    CLIENT_ID("clientId", "Client id must be above 0"),
    TIER("tier", "Tier must be one that clients have"),
    REVISION("revision", "Revision must be above 0"),
    RATE("maxRequestsPerSecond", "Requests a second must be 1 to " + ClientRecord.MAX_REQUESTS_PER_SECOND),
    MARKUP("markupTicks", "Markup must be " + Overlay.MIN_MARKUP_TICKS + " to " + Overlay.MAX_MARKUP_TICKS + " ticks"),
    SKEW("skewTicks", "Skew must be within " + Overlay.MAX_SKEW_TICKS + " ticks either way"),
    MIN_SPREAD("minSpreadTicks", "Minimum spread must be " + Overlay.MIN_SPREAD_TICKS + " to "
            + Overlay.MAX_SPREAD_TICKS + " ticks"),
    MAX_AMOUNT("maxAmount", "Largest amount must be above 0");

    /** The field's name in the HTTP API. */
    public final String field;
    /** For people. */
    public final String text;

    OverlayProblem(String field, String text) {
        this.field = field;
        this.text = text;
    }
}
