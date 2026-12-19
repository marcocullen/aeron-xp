package org.starquake.rfq;

import org.starquake.config.Overlay;

/**
 * What one client is shown for a tier's price: markup, then skew, then the minimum spread. It depends on nothing but its
 * arguments.
 *
 * <p>The tier's bid must be above 0, its ask above that and at most {@link LastQuotes#MAX_PRICE}, and the overlay within its
 * limits. Then nothing here can overflow, and the ask is always above the bid: a discount that takes the two past each
 * other leaves the minimum spread, which is at least a tick, around the same middle. The bid may come out at 0 or below, and
 * is no price then.
 */
final class ClientPrice {
    private ClientPrice() {
    }

    static long bid(long tierBid, long tierAsk, Overlay overlay, long tickUnits) {
        long bid = tierBid + (overlay.skewTicks - overlay.markupTicks) * tickUnits;
        long ask = tierAsk + (overlay.skewTicks + overlay.markupTicks) * tickUnits;
        long minSpread = overlay.minSpreadTicks * tickUnits;
        // Floor and not plain division, which rounds a negative number up and so towards the middle.
        return ask - bid >= minSpread ? bid : Math.floorDiv(bid + ask - minSpread, 2 * tickUnits) * tickUnits;
    }

    static long ask(long tierBid, long tierAsk, Overlay overlay, long tickUnits) {
        long bid = tierBid + (overlay.skewTicks - overlay.markupTicks) * tickUnits;
        long ask = tierAsk + (overlay.skewTicks + overlay.markupTicks) * tickUnits;
        long minSpread = overlay.minSpreadTicks * tickUnits;
        return ask - bid >= minSpread ? ask : Math.ceilDiv(bid + ask + minSpread, 2 * tickUnits) * tickUnits;
    }
}
