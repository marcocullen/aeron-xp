package org.starquake.runtime;

import org.agrona.concurrent.NoOpIdleStrategy;
import org.agrona.concurrent.UnsafeBuffer;
import org.agrona.concurrent.status.AtomicCounter;
import org.agrona.concurrent.status.CountersManager;
import org.junit.jupiter.api.Test;

import java.nio.ByteBuffer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class WatchedIdleTest {
    private static final long TURN_NANOS = 2_000_000;

    private final AtomicCounter working = new CountersManager(new UnsafeBuffer(ByteBuffer.allocateDirect(4096)),
            new UnsafeBuffer(ByteBuffer.allocateDirect(1024))).newCounter("working");
    private final WatchedIdle idle = new WatchedIdle(NoOpIdleStrategy.INSTANCE, working);

    @Test
    void addsUpOnlyTheTurnsThatHadWork() {
        idle.idle(0);
        takeATurn();
        idle.idle(0);
        assertEquals(0, working.get(), "looked for work and found none");

        takeATurn();
        idle.idle(1);
        long first = working.get();
        assertTrue(first >= TURN_NANOS, () -> first + " ns");

        takeATurn();
        idle.idle(3);
        assertTrue(working.get() >= first + TURN_NANOS);
    }

    private static void takeATurn() {
        long end = System.nanoTime() + TURN_NANOS;
        while (System.nanoTime() - end < 0) {
            Thread.onSpinWait();
        }
    }
}
