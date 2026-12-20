package org.starquake.observe;

/** Everything we time, in the order a tick goes through it. The ids go on the wire, so never reuse or change one. */
public enum Stage {
    VENDOR_HOP(1, "feed.vendor-hop", "Vendor to feed handler"),
    MAP(2, "feed.map", "Decode and map"),
    CLEANSE(3, "feed.cleanse", "Cleanse"),
    FEED_PUBLISH(4, "feed.publish", "Publish quote"),
    /** Receive to sent: the whole feed handler. */
    FEED_TOTAL(5, "feed.total", "Feed handler total"),

    ENGINE_HOP(10, "engine.hop", "Feed handler to engine"),
    STORE(11, "engine.store", "Decode and store"),
    DIRTY_WAIT(12, "engine.dirty-wait", "Wait for its turn"),
    AGGREGATE(13, "engine.aggregate", "Aggregate"),
    /** Only for a price that was held back on purpose: from the first change it was held for until its turn. */
    THROTTLE_HOLD(16, "engine.throttle-hold", "Held by the throttle"),
    PRICE(14, "engine.price", "Price"),
    CLIENT_PUBLISH(15, "engine.publish", "Publish client quote"),

    /** The newest quote in a price that was not held: feed handler receive to client quote sent. */
    TICK_TO_QUOTE(20, "total.tick-to-quote", "Tick to quote"),
    /** The same for the oldest quote waiting to be priced, held or not, so it shows what conflation hides. */
    QUOTE_AGE(21, "total.oldest-quote", "Oldest quote in the price"),

    RFQ_HOP(30, "rfq.hop", "Engine to RFQ service"),
    /** Chosen, not slow: how long the best price in an answer had been there when somebody asked. */
    RFQ_SHELF(31, "rfq.shelf", "Price waits to be asked for"),
    RFQ_ANSWER(32, "rfq.answer", "Answer a request");

    public final int id;
    /** The name in the JSON. */
    public final String key;
    public final String label;

    Stage(int id, String key, String label) {
        this.id = id;
        this.key = key;
        this.label = label;
    }
}
