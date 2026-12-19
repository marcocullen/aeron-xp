package org.starquake.engine;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class DirtyPairsTest {
    private final DirtyPairs dirty = new DirtyPairs(3);

    @Test
    void addsAWaitingPairOnlyOnce() {
        assertTrue(dirty.mark(1));
        assertFalse(dirty.mark(1));

        assertEquals(1, dirty.take());
        assertEquals(DirtyPairs.NONE, dirty.take());
        assertTrue(dirty.mark(1));
    }

    @Test
    void takesTheOldestChangeFirstHoweverOftenAnotherChanges() {
        dirty.mark(2);
        dirty.mark(0);
        dirty.mark(2);
        dirty.mark(1);

        assertEquals(2, dirty.take());
        dirty.mark(2);
        assertEquals(0, dirty.take());
        assertEquals(1, dirty.take());
        assertEquals(2, dirty.take());
    }

    @Test
    void holdsEveryPairWhereverTheQueueStarts() {
        for (int round = 0; round < 10; round++) {
            for (int slot = 0; slot < 3; slot++) {
                assertTrue(dirty.mark(slot));
            }
            for (int slot = 0; slot < 3; slot++) {
                assertEquals(slot, dirty.take());
            }
            assertEquals(DirtyPairs.NONE, dirty.take());
            // Moves the start on by one, so each round wraps at a different place.
            dirty.mark(0);
            dirty.take();
        }
    }

    @Test
    void aClearedSlotIsSkippedAndCanBeMarkedAgain() {
        DirtyPairs dirty = new DirtyPairs(3);
        dirty.mark(0);
        dirty.mark(1);

        assertTrue(dirty.clear(0));
        assertFalse(dirty.clear(0));
        assertFalse(dirty.isEmpty());
        assertEquals(1, dirty.take());
        assertTrue(dirty.isEmpty());
        assertEquals(DirtyPairs.NONE, dirty.take());

        // Over and over, so that an entry left behind would fill the queue.
        for (int i = 0; i < 10; i++) {
            assertTrue(dirty.mark(2));
            assertTrue(dirty.clear(2));
            assertTrue(dirty.isEmpty());
            assertTrue(dirty.mark(2));
            assertTrue(dirty.mark(0));
            assertEquals(2, dirty.take());
            assertEquals(0, dirty.take());
            assertEquals(DirtyPairs.NONE, dirty.take());
        }
    }
}
