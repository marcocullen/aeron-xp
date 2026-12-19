package org.starquake.runtime;

import io.aeron.driver.MediaDriver;
import io.aeron.driver.ThreadingMode;
import org.agrona.concurrent.BackoffIdleStrategy;
import org.agrona.concurrent.BusySpinIdleStrategy;
import org.agrona.concurrent.NoOpIdleStrategy;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;

class LowLatencyTest {
    @Test
    void isOffUnlessAskedFor() {
        assertFalse(LowLatency.ON);
        assertFalse(LowLatency.AGENT_SPIN);
        assertEquals(ThreadingMode.SHARED, LowLatency.driverContext().threadingMode());
        assertInstanceOf(BackoffIdleStrategy.class, LowLatency.criticalThreadIdleStrategy());
    }

    @Test
    void spinningTheAgentAloneLeavesTheDriverShared() {
        // SPIN_AGENT feeds the same seam as LOW_LATENCY, so the agent spins and nothing else changes.
        assertEquals(ThreadingMode.SHARED, LowLatency.driverContext(false).threadingMode());
        assertInstanceOf(BusySpinIdleStrategy.class, LowLatency.criticalThreadIdleStrategy(true));
        assertInstanceOf(BackoffIdleStrategy.class, LowLatency.criticalThreadIdleStrategy(false));
    }

    @Test
    void neverSleepsWhenOn() {
        MediaDriver.Context context = LowLatency.driverContext(true);

        assertEquals(ThreadingMode.DEDICATED, context.threadingMode());
        assertInstanceOf(NoOpIdleStrategy.class, context.senderIdleStrategy());
        assertInstanceOf(NoOpIdleStrategy.class, context.receiverIdleStrategy());
        assertInstanceOf(BusySpinIdleStrategy.class, context.conductorIdleStrategy());
        assertInstanceOf(BusySpinIdleStrategy.class, LowLatency.criticalThreadIdleStrategy(true));
    }
}
