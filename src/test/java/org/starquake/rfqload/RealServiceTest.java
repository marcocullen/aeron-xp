package org.starquake.rfqload;

import io.aeron.Aeron;
import io.aeron.driver.MediaDriver;
import org.agrona.concurrent.SystemNanoClock;
import org.agrona.concurrent.UnsafeBuffer;
import org.agrona.concurrent.status.CountersManager;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.starquake.FreePort;
import org.starquake.observe.RfqObserver;
import org.starquake.refdata.PairRegistry;
import org.starquake.rfq.RfqChannels;
import org.starquake.rfq.RfqService;
import org.starquake.rfq.RfqServiceArgs;
import org.starquake.rfq.RfqStatus;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The simulator and the client library against two real instances, with quotes and clients from a test. */
@Timeout(60)
class RealServiceTest {
    /** One instance with a Media Driver of its own, as its process would have. */
    private static final class Instance implements AutoCloseable {
        private final String requests = "aeron:udp?endpoint=localhost:" + FreePort.udp();
        private final String answers = "aeron:udp?control-mode=response|term-length=256k|control=localhost:" + FreePort.udp();
        private final MediaDriver driver = MediaDriver.launch(RfqChannels.driverContext());
        private final Aeron aeron = Aeron.connect(new Aeron.Context().aeronDirectoryName(driver.aeronDirectoryName()));
        private final RfqService service;

        private Instance(int id, PlayedMarket market) {
            service = new RfqService(aeron, new RfqServiceArgs(id, market.quotesFrom(), market.clientsFrom(),
                    "aeron:udp?endpoint=localhost:" + FreePort.udp(), requests, answers, "unused", true),
                    PairRegistry.DEFAULT, SystemNanoClock.INSTANCE, RfqObserver.NONE, new CountersManager(
                    new UnsafeBuffer(ByteBuffer.allocateDirect(64 * 1024)),
                    new UnsafeBuffer(ByteBuffer.allocateDirect(16 * 1024))));
            service.start();
        }

        @Override
        public void close() throws Exception {
            service.close();
            aeron.close();
            driver.close();
        }
    }

    @Test
    void everyAnswerIsRightWhileClientsChangeAndAlsoWhenAnInstanceIsKilled() throws Exception {
        List<PhaseResult> results = new ArrayList<>();
        try (PlayedMarket market = new PlayedMarket(1_000, 4_000, 200);
             Instance one = new Instance(1, market);
             Instance two = new Instance(2, market);
             RfqLoad load = new RfqLoad(LoadOptions.parse("clients=1000", "connections=8", "rate=2000", "seconds=3",
                     "warmup=1", "requests=" + one.requests + "," + two.requests,
                     "answers=" + one.answers + "," + two.answers, "quotesFrom=" + market.quotesFrom(),
                     "clientsFrom=" + market.clientsFrom(), "checkOneIn=5"))) {
            Thread killer = new Thread(() -> {
                try {
                    TimeUnit.MILLISECONDS.sleep(1_000);
                    one.close();
                } catch (Exception e) {
                    throw new AssertionError(e);
                }
            });
            assertTrue(load.run(result -> {
                results.add(result);
                if (results.size() == 1) {
                    killer.start();
                }
            }, line -> { }), () -> results.getLast().summary());
            killer.join();
        }
        PhaseResult steady = results.getLast();
        assertEquals(6_000, steady.answered() + steady.unanswered);
        assertEquals(0, steady.unanswered, steady.summary());
        assertTrue(steady.secondAttempts > 0, "some were in flight at the one that was killed");
        assertTrue(steady.fromTimetable.max() < TimeUnit.SECONDS.toNanos(1), steady.summary());
        assertTrue(steady.answers(RfqStatus.QUOTED) > 5_000, steady.summary());
        assertEquals(0, steady.answers(RfqStatus.BUSY), steady.summary());

        assertTrue(steady.checks.right > 1_000, steady.checks.toJson());
        assertEquals(0, steady.checks.wrong, steady.checks.examples.toString());
        assertTrue(steady.checks.unknownQuote + steady.checks.unknownRecord < 50, steady.checks.toJson());
        for (int tier = 1; tier <= 4; tier++) {
            assertTrue(steady.journeys[tier].whole.histogram.getTotalCount() > 0, "tier " + tier);
        }
        assertEquals(0, steady.journeys[0].whole.histogram.getTotalCount(), "every client's tier is known");
    }
}
