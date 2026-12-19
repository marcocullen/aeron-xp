package org.starquake.engine;

import org.starquake.codec.LadderQuote;

/** Decides whether a well formed quote is fit to price from. The real rules are still to come. */
@FunctionalInterface
public interface Cleanser {
    Cleanser ACCEPT_ALL = quote -> true;

    boolean accept(LadderQuote quote);
}
