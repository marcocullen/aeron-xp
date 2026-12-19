package org.starquake.refdata;

/** Who a price is for. Each has a stream of its own, so one that is slow holds up no other. The ids go on the wire. */
public enum ClientTier {
    /** The desk's own view of the market, with nothing added. No client ever sees it. */
    HOUSE(0, "House", 2200),
    PLATINUM(1, "Platinum", 2101),
    GOLD(2, "Gold", 2102),
    SILVER(3, "Silver", 2103),
    BRONZE(4, "Bronze", 2104);

    /** Ids are 0 up to this, so state can be kept in arrays. */
    public static final int COUNT = values().length;

    private static final ClientTier[] BY_ID = values();

    public final int id;
    public final String label;
    public final int streamId;

    ClientTier(int id, String label, int streamId) {
        this.id = id;
        this.label = label;
        this.streamId = streamId;
    }

    public static boolean isKnown(int id) {
        return id >= 0 && id < COUNT;
    }

    /** @param id must be {@link #isKnown known} */
    public static ClientTier of(int id) {
        return BY_ID[id];
    }
}
