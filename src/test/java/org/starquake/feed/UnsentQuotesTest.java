package org.starquake.feed;

import org.junit.jupiter.api.Test;
import org.starquake.codec.LadderQuote;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class UnsentQuotesTest {
    private final UnsentQuotes unsent = new UnsentQuotes(4);
    private final LadderQuote quote = new LadderQuote();

    @Test
    void keepsOnlyTheLatestOfEachSource() {
        put(2, 10);
        put(2, 11);

        assertEquals(2, unsent.next());
        assertEquals(11, unsent.get(2).quoteId);
        unsent.remove(2);
        assertTrue(unsent.isEmpty());
    }

    @Test
    void movesOnOnlyWhenAQuoteIsRemoved() {
        put(3, 1);
        put(1, 2);

        assertEquals(1, unsent.next());
        assertEquals(1, unsent.next());
        unsent.remove(1);
        put(0, 3);

        // Carries on from where it was, so a source with a low number cannot always go first.
        assertEquals(3, unsent.next());
        unsent.remove(3);
        assertEquals(0, unsent.next());
        unsent.remove(0);
        assertTrue(unsent.isEmpty());
    }

    @Test
    void removingASourceThatIsNotWaitingChangesNothing() {
        put(1, 1);

        unsent.remove(0);

        assertFalse(unsent.isEmpty());
    }

    private void put(int source, long quoteId) {
        quote.quoteId = quoteId;
        unsent.put(source, quote);
    }
}
