package org.starquake.rfq;

/**
 * More about a {@link RfqStatus#NO_MATCH}: the first filter that left nothing. The filters are {@link #AMOUNT} to
 * {@link #SPREAD}, in the order they are applied. {@link #PAIR} is never one: without a price for the pairs asked for,
 * it is a {@link RfqStatus#NO_PRICE}. With a {@link RfqStatus#BAD_REQUEST} it is the field that is wrong. The ids go on
 * the wire, so never reuse or change one.
 */
public enum RfqReason {
    NONE(0),
    PAIR(1),
    AMOUNT(2),
    /** The amount is more than this client may ask for. */
    CLIENT(3),
    AGE(4),
    SPREAD(5),
    BASE_CURRENCY(6),
    SIDE(7),
    MAX_RESULTS(8);

    private static final RfqReason[] BY_ID = values();

    public final int id;

    RfqReason(int id) {
        this.id = id;
    }

    public static boolean isKnown(int id) {
        return id >= 0 && id < BY_ID.length;
    }

    /** @param id must be {@link #isKnown known} */
    public static RfqReason of(int id) {
        return BY_ID[id];
    }
}
