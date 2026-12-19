package org.starquake.engine;

import org.starquake.codec.LadderQuote;

/**
 * Decides whether a well formed quote is fit to price from. The real rules are still to come.
 *
 * <p>It must not throw: Aeron would move past the quote, and the price it replaces would stay live.
 */
@FunctionalInterface
public interface Cleanser {
    Cleanser ACCEPT_ALL = quote -> true;

    boolean accept(LadderQuote quote);
}
