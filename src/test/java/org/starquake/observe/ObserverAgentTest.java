package org.starquake.observe;

import io.aeron.Aeron;
import io.aeron.CommonContext;
import io.aeron.FragmentAssembler;
import io.aeron.Publication;
import io.aeron.Subscription;
import io.aeron.driver.MediaDriver;
import io.aeron.driver.ThreadingMode;
import org.agrona.concurrent.UnsafeBuffer;
import org.agrona.concurrent.status.CountersManager;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

@Timeout(10)
class ObserverAgentTest {
    private static final long SECOND = TimeUnit.SECONDS.toNanos(1);

    private final CountersManager counters = new CountersManager(
            new UnsafeBuffer(ByteBuffer.allocateDirect(16 * 1024)),
            new UnsafeBuffer(ByteBuffer.allocateDirect(4 * 1024)));
    private final ProcessReportCodec codec = new ProcessReportCodec();
    private final List<ProcessReport> reports = new ArrayList<>();

    private long now;
    private MediaDriver driver;
    private Aeron aeron;
    private Publication publication;
    private ObserverAgent agent;

    @BeforeEach
    void start() {
        driver = MediaDriver.launch(new MediaDriver.Context()
                .aeronDirectoryName(CommonContext.generateRandomDirName())
                .threadingMode(ThreadingMode.SHARED)
                .dirDeleteOnShutdown(true));
        aeron = Aeron.connect(new Aeron.Context().aeronDirectoryName(driver.aeronDirectoryName()));
        publication = aeron.addPublication("aeron:ipc", Observations.STREAM_ID);
        agent = newAgent(1024 * 1024);
    }

    @AfterEach
    void stop() {
        aeron.close();
        driver.close();
    }

    @Test
    void reportsEachSecondOnItsOwn() {
        counters.newCounter("received").setOrdered(9);
        try (Subscription service = connect()) {
            agent.ring().onQuoteSent(0, 100, 110, 130, 170);
            agent.ring().onQuoteSent(0, 200, 210, 230, 270);
            agent.doWork();
            assertEquals(0, service.poll((buffer, offset, length, header) -> { }, 10), "not before the second is over");

            endSecond();
            agent.ring().onQuoteSent(0, 100, 110, 130, 175);
            endSecond();
            receive(service, 2);

            ProcessReport first = reports.getFirst();
            assertEquals("feed-handler-1", first.process());
            assertEquals(Map.of("received", 9L), first.counters());
            assertEquals(ProcessKind.FEED_HANDLER.stages, first.stages().keySet());
            assertEquals(Reports.histogram(70, 70), first.stages().get(Stage.FEED_TOTAL));
            assertEquals(Reports.histogram(75), reports.getLast().stages().get(Stage.FEED_TOTAL));
            assertEquals(first.runId(), reports.getLast().runId());
        }
    }

    @Test
    void dropsTheSecondIfNobodyListens() {
        agent.ring().onQuoteSent(0, 100, 110, 130, 170);
        endSecond();

        try (Subscription service = connect()) {
            endSecond();
            receive(service, 1);
            assertEquals(Set.of(), reports.getFirst().stages().keySet());
        }
    }

    @Test
    void neverWaitsForAServiceThatDoesNotRead() {
        publication = aeron.addPublication("aeron:ipc?term-length=64k", Observations.STREAM_ID + 1);
        agent = newAgent(1024 * 1024);
        try (Subscription stuck = aeron.addSubscription("aeron:ipc?term-length=64k", Observations.STREAM_ID + 1)) {
            awaitConnected(stuck);
            Random random = new Random(1);
            for (int second = 0; second < 100; second++) {
                for (int i = 0; i < 50; i++) {
                    agent.ring().onQuoteSent(0, 0, 0, 0, random.nextInt(1_000_000));
                }
                endSecond();
            }
            assertEquals(0, agent.ring().lost());
        }
    }

    @Test
    void reportsHowManyRecordsWereLost() {
        agent = newAgent(1024);
        try (Subscription service = connect()) {
            for (int i = 0; i < 100; i++) {
                agent.ring().onQuoteSent(0, 0, 0, 0, 0);
            }
            endSecond();
            receive(service, 1);
            assertEquals(79, reports.getFirst().lostRecords());
        }
    }

    @Test
    void sumsUpTheLastSecondInALine() {
        agent.ring().onQuoteSent(0, 100, 110, 130, 170);
        endSecond();
        assertEquals("feed.total: count=1 p50=70ns p99=70ns p99.9=70ns lostRecords=0", agent.summary());
    }

    @Test
    void everyStartIsANewRun() {
        ObserverAgent restarted = newAgent(1024);
        try (Subscription service = connect()) {
            endSecond();
            restarted.doWork();
            receive(service, 2);
            assertNotEquals(reports.getFirst().runId(), reports.getLast().runId());
        }
    }

    private ObserverAgent newAgent(int ringCapacity) {
        return new ObserverAgent("feed-handler-1", ProcessKind.FEED_HANDLER, ringCapacity, counters, publication,
                () -> now);
    }

    private void endSecond() {
        now += SECOND;
        agent.doWork();
    }

    private Subscription connect() {
        Subscription service = aeron.addSubscription("aeron:ipc", Observations.STREAM_ID);
        awaitConnected(service);
        return service;
    }

    private void awaitConnected(Subscription service) {
        while (!service.isConnected() || !publication.isConnected()) {
            Thread.onSpinWait();
        }
    }

    private void receive(Subscription service, int count) {
        FragmentAssembler assembler = new FragmentAssembler((buffer, offset, length, header) ->
                reports.add(codec.decode(buffer, offset)));
        while (reports.size() < count) {
            service.poll(assembler, 10);
        }
    }
}
