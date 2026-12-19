package org.starquake.feed;

import org.starquake.codec.LadderQuote;

/**
 * The latest quote of each source that the publication would not take. A newer quote replaces the one waiting, so there is
 * at most one per source, and what is sent in the end is never out of date.
 *
 * <p>Not thread safe. Allocates nothing after construction.
 */
final class UnsentQuotes {
    private final LadderQuote[] quotes;
    private final boolean[] waiting;
    private int count;
    private int cursor;

    UnsentQuotes(int sourceCount) {
        quotes = new LadderQuote[sourceCount];
        for (int i = 0; i < sourceCount; i++) {
            quotes[i] = new LadderQuote();
        }
        waiting = new boolean[sourceCount];
    }

    void put(int source, LadderQuote quote) {
        quotes[source].copyFrom(quote);
        if (!waiting[source]) {
            waiting[source] = true;
            count++;
        }
    }

    /** Call when a quote of this source has been sent: whatever was waiting is now older than that. */
    void remove(int source) {
        if (waiting[source]) {
            waiting[source] = false;
            count--;
        }
    }

    boolean isEmpty() {
        return count == 0;
    }

    /** A source with a quote waiting. It moves on once that is removed, so every source gets its turn. */
    int next() {
        while (!waiting[cursor]) {
            cursor = cursor + 1 < waiting.length ? cursor + 1 : 0;
        }
        return cursor;
    }

    LadderQuote get(int source) {
        return quotes[source];
    }
}
