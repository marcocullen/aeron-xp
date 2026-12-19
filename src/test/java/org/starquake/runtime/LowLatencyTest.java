package org.starquake.runtime;

import io.aeron.driver.MediaDriver;
import io.aeron.driver.ThreadingMode;
import org.agrona.concurrent.BackoffIdleStrategy;
import org.agrona.concurrent.BusySpinIdleStrategy;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;

class LowLatencyTest {
    @Test
    void isOffUnlessAskedFor() {
        assertFalse(LowLatency.ON);
        assertEquals(ThreadingMode.SHARED, LowLatency.driverContext().threadingMode());
        assertInstanceOf(BackoffIdleStrategy.class, LowLatency.criticalThreadIdleStrategy());
    }

    @Test
    void neverSleepsWhenOn() {
        MediaDriver.Context context = LowLatency.driverContext(true);

        assertEquals(ThreadingMode.SHARED, context.threadingMode(), "one driver thread, so two for each process");
        assertInstanceOf(BusySpinIdleStrategy.class, context.sharedIdleStrategy());
        assertEquals(LowLatency.driverContext(false).initialWindowLength(), context.initialWindowLength());
        assertInstanceOf(BusySpinIdleStrategy.class, LowLatency.criticalThreadIdleStrategy(true));
    }
}
