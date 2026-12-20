package org.starquake.rfq;

/** What the client wants to do with the base currency. The ids go on the wire. */
public enum Side {
    BUY(1),
    SELL(2),
    TWO_WAY(3);

    public final int id;

    Side(int id) {
        this.id = id;
    }

    public static boolean isKnown(int id) {
        return id >= BUY.id && id <= TWO_WAY.id;
    }
}
