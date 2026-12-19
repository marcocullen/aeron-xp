package org.starquake.engine;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLongArray;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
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
    void survivesAHandlerThatKeepsThrowing() {
        ConflatingRing ring = new ConflatingRing(2);
        for (int i = 0; i < 100; i++) {
            assertTrue(ring.publish(0));
            ring.publish(1);
            RuntimeException bug = new RuntimeException("pricing bug");
            assertSame(bug, assertThrows(RuntimeException.class, () -> ring.drain(slot -> {
                throw bug;
            }, 10)));
            // The failed slot is consumed and the one behind it is still there.
            assertEquals(1, ring.drain(seen::add, 10));
            assertEquals(1, seen.removeLast());
        }
    }

    /**
     * An update can only be lost if it is the last one for its slot, so this runs many short rounds. In each, every slot
     * starts out pending and gets one last write while the consumer is clearing it.
     */
    @Test
    void neverLosesTheLastUpdate() throws InterruptedException {
        int slots = 256;
        int rounds = 10_000;
        ConflatingRing ring = new ConflatingRing(slots);
        AtomicLongArray latest = new AtomicLongArray(slots);
        long[] read = new long[slots];
        AtomicInteger started = new AtomicInteger();
        AtomicInteger written = new AtomicInteger();
        AtomicInteger finished = new AtomicInteger();
        Thread consumer = new Thread(() -> {
            PairHandler handler = slot -> read[slot] = latest.getAcquire(slot);
            for (int round = 1; round <= rounds; round++) {
                while (started.get() < round) {
                    Thread.onSpinWait();
                }
                boolean last;
                do {
                    // Checked before draining, so the last drain starts after the last write.
                    last = written.get() == round;
                    ring.drain(handler, slots);
                } while (!last);
                finished.set(round);
            }
        });
        // So that a failed assertion here cannot leave it keeping the JVM alive.
        consumer.setDaemon(true);
        consumer.start();

        for (int round = 1; round <= rounds; round++) {
            writeAll(ring, latest, 2L * round);
            started.set(round);
            writeAll(ring, latest, 2L * round + 1);
            written.set(round);
            while (finished.get() < round && consumer.isAlive()) {
                Thread.onSpinWait();
            }
            assertEquals(round, finished.get(), "the consumer died");
            for (int slot = 0; slot < slots; slot++) {
                assertEquals(2L * round + 1, read[slot]);
            }
        }
        consumer.join();
    }

    private static void writeAll(ConflatingRing ring, AtomicLongArray latest, long value) {
        for (int slot = 0; slot < latest.length(); slot++) {
            // A release store, like the end of a seqlock write.
            latest.setRelease(slot, value);
            ring.publish(slot);
        }
    }
}
