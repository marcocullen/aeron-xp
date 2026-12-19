package org.starquake.rfq;

/** What became of a request. The ids go on the wire, so never reuse or change one. */
public enum RfqStatus {
    /** At least one match, best first. */
    QUOTED(1),
    /** There are prices, but none passes. {@link RfqReason} names the first filter that left nothing. */
    NO_MATCH(2),
    /** No usable price for what was asked: switched off for the tier or the client, withdrawn, or the engine is silent. */
    NO_PRICE(3),
    /** {@link RfqReason} names the field. */
    BAD_REQUEST(4),
    /** The list of clients is complete, and this one is not in it. */
    UNKNOWN_CLIENT(5),
    /** This instance has not heard the whole list of clients yet. Another one may have. */
    NOT_READY(6),
    /** The client asks more often than it may, or too much is waiting. */
    BUSY(7);

    private static final RfqStatus[] BY_ID = values();

    public final int id;

    RfqStatus(int id) {
        this.id = id;
    }

    public static boolean isKnown(int id) {
        return id >= 1 && id <= BY_ID.length;
    }

    /** @param id must be {@link #isKnown known} */
    public static RfqStatus of(int id) {
        return BY_ID[id - 1];
    }
}
