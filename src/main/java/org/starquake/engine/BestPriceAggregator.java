package org.starquake.engine;

import java.util.Arrays;

/**
 * The highest bid and the lowest ask in each band, whoever they come from. The simplest rule, and a trusting one: the
 * best price is also the likeliest to be stale or wrong.
 *
 * <p>Not thread safe.
 */
public final class BestPriceAggregator implements Aggregator {
    // Which source is winning each band so far.
    private final int[] bidSources;
    private final int[] askSources;

    public BestPriceAggregator(int bandCount) {
        bidSources = new int[bandCount];
        askSources = new int[bandCount];
    }

    @Override
    public void aggregate(LatestQuotes quotes, int slot, CompositeBook into) {
        int bandCount = quotes.bandCount();
        int sourceCount = quotes.sourceCount();
        Arrays.fill(into.bids, LatestQuotes.NO_BID);
        Arrays.fill(into.asks, LatestQuotes.NO_ASK);

        // Ascending order and a strict comparison: a tie goes to the lower feed, then the lower LP id, so a replay gives
        // the same book.
        for (int source = 0; source < sourceCount; source++) {
            for (int band = 0; band < bandCount; band++) {
                long bid = quotes.bid(slot, source, band);
                if (bid > into.bids[band]) {
                    into.bids[band] = bid;
                    bidSources[band] = source;
                }
                long ask = quotes.ask(slot, source, band);
                if (ask < into.asks[band]) {
                    into.asks[band] = ask;
                    askSources[band] = source;
                }
            }
        }

        for (int band = 0; band < bandCount; band++) {
            if (into.bids[band] == LatestQuotes.NO_BID) {
                into.bids[band] = CompositeBook.NO_PRICE;
                into.asks[band] = CompositeBook.NO_PRICE;
                into.bidFeeds[band] = CompositeBook.NO_SOURCE;
                into.askFeeds[band] = CompositeBook.NO_SOURCE;
            } else {
                nameSources(quotes, slot, band, into);
            }
        }
    }

    private void nameSources(LatestQuotes quotes, int slot, int band, CompositeBook into) {
        int bidSource = bidSources[band];
        into.bidFeeds[band] = quotes.feedOf(bidSource);
        into.bidLpIds[band] = quotes.lpIdOf(bidSource);
        into.bidQuoteIds[band] = quotes.quoteId(slot, bidSource);
        int askSource = askSources[band];
        into.askFeeds[band] = quotes.feedOf(askSource);
        into.askLpIds[band] = quotes.lpIdOf(askSource);
        into.askQuoteIds[band] = quotes.quoteId(slot, askSource);
    }
}
