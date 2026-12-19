package org.starquake.engine;

import org.starquake.codec.ClientQuote;

/** Turns what the market says about one pair into what we show a client. */
@FunctionalInterface
public interface Pricer {
    /**
     * @param book read only
     * @param into reused, so the band count must be set every time. Leave out any band a client must not trade on. With
     *             none left the quote is still sent, as it tells the client to stop. The caller fills in everything but
     *             the bands
     */
    void price(CompositeBook book, ClientQuote into);
}
