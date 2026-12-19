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
}
