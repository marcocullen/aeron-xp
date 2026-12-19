package org.starquake.engine;

import org.starquake.codec.ClientQuote;

/** Sends the client quotes of one tier on their way. */
@FunctionalInterface
public interface QuotePublisher {
    /**
     * Never waits.
     *
     * @param quote reused for every pair, so read it before returning and keep no reference
     * @return false if it could not be sent. The tier is then priced again a little later, from the latest quotes
     */
    boolean publish(ClientQuote quote);
}
