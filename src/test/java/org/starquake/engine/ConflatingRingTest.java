package org.starquake.engine;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLongArray;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

@Timeout(60)
class ConflatingRingTest {
    private final List<Integer> seen = new ArrayList<>();

    @Test
    void queuesASlotOnceUntilItIsDrained() {
        ConflatingRing ring = new ConflatingRing(4);

        assertTrue(ring.publish(2));
        for (int i = 0; i < 999; i++) {
            assertFalse(ring.publish(2));
        }
        assertEquals(1, ring.drain(seen::add, 10));
        assertEquals(0, ring.drain(seen::add, 10));

        assertTrue(ring.publish(2));
        ring.drain(seen::add, 10);
        assertEquals(List.of(2, 2), seen);
    }

    @Test
    void stopsAtTheLimitAndKeepsTheRest() {
        ConflatingRing ring = new ConflatingRing(3);
        ring.publish(0);
        ring.publish(1);
        ring.publish(2);

        assertEquals(2, ring.drain(seen::add, 2));
        assertEquals(1, ring.drain(seen::add, 2));
        assertEquals(List.of(0, 1, 2), seen);
    }

    /** The worst case: every slot is queued again while the batch holding all of them is not yet released. */
    @Test
    void neverFillsWhenEverySlotIsRepublishedDuringABatch() {
        for (int slots = 1; slots <= 9; slots++) {
            ConflatingRing ring = new ConflatingRing(slots);
            int count = slots;
            for (int slot = 0; slot < count; slot++) {
                ring.publish(slot);
            }
            for (int round = 0; round < 100; round++) {
                int drained = ring.drain(slot -> {
                    if (slot == count - 1) {
                        for (int again = 0; again < count; again++) {
                            ring.publish(again);
                        }
                    }
                }, Integer.MAX_VALUE);
                assertEquals(count, drained);
            }
        }
    }

    @Test
    void neverLosesTheLastUpdate() throws InterruptedException {
        int slots = 4;
        long writes = 2_000_000;
        ConflatingRing ring = new ConflatingRing(slots);
        AtomicLongArray latest = new AtomicLongArray(slots);
        AtomicBoolean done = new AtomicBoolean();
        AtomicReference<Throwable> failure = new AtomicReference<>();
        Thread writer = new Thread(() -> {
            try {
                for (long n = 1; n <= writes; n++) {
                    int slot = (int) (n % slots);
                    // A release store, like the end of a seqlock write.
                    latest.setRelease(slot, n);
                    ring.publish(slot);
                }
            } catch (Throwable t) {
                failure.set(t);
            } finally {
                // Always, or a failed writer would leave the reader looping for ever.
                done.set(true);
            }
        });
        long[] read = new long[slots];
        PairHandler reader = slot -> read[slot] = latest.getAcquire(slot);

        writer.start();
        while (!done.get()) {
            ring.drain(reader, slots);
        }
        writer.join();
        assertNull(failure.get());
        while (ring.drain(reader, slots) > 0) {
            // Whatever is still queued.
        }

        long[] written = new long[slots];
        for (int slot = 0; slot < slots; slot++) {
            written[slot] = latest.get(slot);
        }
        assertArrayEquals(written, read);
    }
}
