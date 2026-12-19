package org.starquake.engine;

import org.starquake.codec.ClientQuote;

/** Sends a client quote on its way. */
@FunctionalInterface
public interface QuotePublisher {
    /**
     * Never waits.
     *
     * @param quote reused for every pair, so read it before returning and keep no reference
     * @return false if it could not be sent. The pair is then priced again, from the latest quotes
     */
    boolean publish(ClientQuote quote);
}
