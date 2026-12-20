package org.starquake.gateway;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.starquake.rfq.AeronRfqClient;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@Timeout(20)
class GatewayMainTest {
    @Test
    void theChannelsOfEachInstanceBelongTogether() {
        assertEquals(List.of(new AeronRfqClient.Instance("a", "c"), new AeronRfqClient.Instance("b", "d")),
                GatewayMain.instances("a,b", "c,d"));
        assertThrows(IllegalArgumentException.class, () -> GatewayMain.instances("a,b", "c"));
    }

    /** 2,000 turns are 10 s asleep, and at most some 0.2 s awake. */
    @Test
    void whoIsAskedWakesUpAndStaysAwakeForTheAnswer() throws InterruptedException {
        QuietIdleStrategy idle = new QuietIdleStrategy();
        long start = System.nanoTime();
        for (int i = 0; i < 20; i++) {
            idle.idle(0);
        }
        long asleep = System.nanoTime() - start;
        // A sleep may end early for no reason, but hardly ever.
        assertTrue(asleep > 50_000_000, asleep + " ns");

        Thread thread = new Thread(() -> {
            for (int i = 0; i < 2_000; i++) {
                idle.idle(0);
                if (i % 200 == 0) {
                    idle.wake();
                }
            }
        });
        start = System.nanoTime();
        thread.start();
        idle.wake();
        thread.join();
        assertTrue(System.nanoTime() - start < 5_000_000_000L);
    }
}
