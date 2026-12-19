package org.starquake.engine;

import org.starquake.codec.ClientQuote;

/** Shows the client the book as it is, with no margin of ours, but only the bands that can be traded on. */
public final class PassThroughPricer implements Pricer {
    @Override
    public void price(CompositeBook book, ClientQuote into) {
        int count = 0;
        for (int band = 0; band < book.bandCount; band++) {
            // Against a crossed price a client could buy from us and sell back to us at a profit, both at once.
            if (book.hasPrice(band) && !book.isCrossed(band)) {
                into.volumes[count] = book.volumes[band];
                into.bids[count] = book.bids[band];
                into.asks[count] = book.asks[band];
                count++;
            }
        }
        into.bandCount = count;
    }
}
