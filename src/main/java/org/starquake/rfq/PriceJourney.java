package org.starquake.rfq;

/**
 * Where the time went between the vendor sending the newest tick in a price and the client having that price, for one match
 * of one answer. The parts add up to the whole. They are the table in docs/RFQ.md, with the throttle's wait apart from the
 * pricing. Mutable and pre-allocated.
 */
public final class PriceJourney {
    /** Vendor sends to feed handler reads. */
    public long marketToEngineNanos;
    /** Feed handler reads to engine sends, without the throttle's wait. */
    public long pricingNanos;
    /** Chosen, not slow: the throttle kept the tick back. */
    public long throttleNanos;
    /** Engine sends to instance stores. */
    public long toServiceNanos;
    /** Chosen too: in the instance, until somebody asked. */
    public long shelfNanos;
    /** Instance begins on the request to instance sends the answer. */
    public long answeringNanos;
    /** Instance sends to client has it. */
    public long flightNanos;

    /**
     * @param match         which one of the answer
     * @param receivedNanos when the client had the answer
     * @return false if it cannot be said, because the clocks of the machines on the way do not compare. Nothing is set then
     */
    public boolean of(RfqAnswer answer, int match, long receivedNanos) {
        long source = answer.newestSourceTimeNanos[match];
        long received = answer.newestReceiveTimeNanos[match];
        long quoteSent = answer.quoteSendTimeNanos[match];
        if (source == RfqAnswer.UNKNOWN_TIME || received == RfqAnswer.UNKNOWN_TIME
                || quoteSent == RfqAnswer.UNKNOWN_TIME) {
            return false;
        }
        marketToEngineNanos = received - source;
        throttleNanos = answer.heldNanos[match];
        pricingNanos = quoteSent - received - throttleNanos;
        toServiceNanos = answer.storeTimeNanos[match] - quoteSent;
        shelfNanos = answer.startTimeNanos - answer.storeTimeNanos[match];
        answeringNanos = answer.sendTimeNanos - answer.startTimeNanos;
        flightNanos = receivedNanos - answer.sendTimeNanos;
        return true;
    }

    /** Vendor to client: how old the market in the price is. */
    public long wholeNanos() {
        return withoutWaitsNanos() + throttleNanos + shelfNanos;
    }

    /** What the system itself costs. */
    public long withoutWaitsNanos() {
        return marketToEngineNanos + pricingNanos + toServiceNanos + answeringNanos + flightNanos;
    }
}
