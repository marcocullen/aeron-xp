package org.starquake.rfq;

import org.starquake.codec.ClientQuote;
import org.starquake.config.ClientRecord;

/**
 * The last quote of every pair for every client tier, and the answers found in them. Feature 26 builds it, and the service
 * thread of Feature 27 alone uses it. It knows nothing of Aeron, reads no clock and never allocates, waits or throws.
 *
 * <p>All times are from one monotonic clock, so they are subtracted, and the difference compared.
 */
public interface PriceBoard {
    /**
     * Keeps the quote, instead of the last one of its pair and tier. One with no bands removes the price.
     *
     * @param tierId    of the stream it came on
     * @param publisher which run of an engine sent it, by any number that differs between them: the stream's session
     * @param quote     reused by the caller, so it is copied
     * @return false if nothing was kept: the pair is unknown, or the quote is not for this tier
     */
    boolean onQuote(int tierId, int publisher, ClientQuote quote, long now);

    /** That engine has gone or was replaced. Removes the prices of this tier that came from it, and no others. */
    void onPublisherLost(int tierId, int publisher);

    /**
     * Finds the best matches.
     *
     * @param request checked already, see {@link RfqRequest#check}
     * @param client  its record, checked already too, which gives the tier and the overlay
     * @param now     when work on the request began
     * @param into    gets the status ({@link RfqStatus#QUOTED}, {@link RfqStatus#NO_MATCH} or {@link RfqStatus#NO_PRICE}),
     *                the reason and the matches, with every time as the quote had it. The other fields are the caller's
     */
    void answer(RfqRequest request, ClientRecord client, long now, RfqAnswer into);
}
