package org.starquake.vendor;

import com.sun.management.ThreadMXBean;
import io.aeron.Aeron;
import io.aeron.CommonContext;
import io.aeron.Publication;
import io.aeron.Subscription;
import io.aeron.driver.MediaDriver;
import io.aeron.driver.ThreadingMode;
import org.agrona.concurrent.UnsafeBuffer;
import org.agrona.concurrent.status.AtomicCounter;
import org.agrona.concurrent.status.CountersManager;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.starquake.vendor.sbe.MessageHeaderDecoder;
import org.starquake.vendor.sbe.VendorTickDecoder;

import java.lang.management.ManagementFactory;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.stream.LongStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

@Timeout(60)
class VendorSimAgentTest {
    private static final long RATE = 200_000;
    private static final long MILLI = TimeUnit.MILLISECONDS.toNanos(1);

    private final CountersManager counters = new CountersManager(
            new UnsafeBuffer(ByteBuffer.allocateDirect(16 * 1024)),
            new UnsafeBuffer(ByteBuffer.allocateDirect(4 * 1024)));
    private final AtomicCounter sent = counters.newCounter("sent");
    private final AtomicCounter dropped = counters.newCounter("dropped");
    private long now;

    private MediaDriver driver;
    private Aeron aeron;

    @BeforeEach
    void startAeron() {
        driver = MediaDriver.launch(new MediaDriver.Context()
                .aeronDirectoryName(CommonContext.generateRandomDirName())
                .threadingMode(ThreadingMode.SHARED)
                .dirDeleteOnShutdown(true));
        aeron = Aeron.connect(new Aeron.Context().aeronDirectoryName(driver.aeronDirectoryName()));
    }

    @AfterEach
    void stopAeron() {
        aeron.close();
        driver.close();
    }

    @Test
    void theSameSeedAndClockGiveTheSameTicks() {
        List<Tick> first = ticksOf(RATE, 50);
        now = 0;

        assertEquals(first, ticksOf(RATE, 50));
        assertTrue(first.size() > 9_000);
        assertEquals(LongStream.range(0, first.size()).boxed().toList(), first.stream().map(Tick::sequence).toList());
    }

    @Test
    void aBusierFeedIsNotAWilderMarket() {
        Map<String, Tick> busy = latestBySource(ticksOf(RATE, 2_000));
        now = 0;
        Map<String, Tick> slow = latestBySource(ticksOf(RATE / 20, 2_000));

        for (String lp : SimMarket.LP_CODES) {
            Tick expected = busy.get("EURUSD" + lp);
            // The slow one is up to some milliseconds old.
            assertEquals(expected.bid(), slow.get("EURUSD" + lp).bid(), 2);
            assertEquals(expected.ask(), slow.get("EURUSD" + lp).ask(), 2);
        }
    }

    /** What an aggregator would see: the best of the newest price of each LP, looked at every millisecond. */
    @Test
    void theBestPricesOfTheLpsRarelyCrossButDiffer() {
        Map<String, Map<String, Tick>> books = new HashMap<>();
        Map<String, Integer> crossed = new HashMap<>();
        Set<String> bestBidders = new HashSet<>();
        int millis = 60_000;
        int looks = 0;
        int different = 0;
        try (Feed feed = new Feed(RATE)) {
            for (int i = 0; i < millis; i++) {
                feed.nextMilli(tick -> books.computeIfAbsent(tick.symbol(), s -> new HashMap<>()).put(tick.lp(), tick));
                for (Map.Entry<String, Map<String, Tick>> book : books.entrySet()) {
                    Tick bestBid = null;
                    Tick bestAsk = null;
                    boolean same = true;
                    for (Tick tick : book.getValue().values()) {
                        same &= bestBid == null || tick.bid() == bestBid.bid() && tick.ask() == bestAsk.ask();
                        bestBid = bestBid == null || tick.bid() > bestBid.bid() ? tick : bestBid;
                        bestAsk = bestAsk == null || tick.ask() < bestAsk.ask() ? tick : bestAsk;
                    }
                    looks++;
                    different += same ? 0 : 1;
                    crossed.merge(book.getKey(), bestBid.bid() > bestAsk.ask() ? 1 : 0, Integer::sum);
                    if (book.getKey().equals("EURUSD")) {
                        bestBidders.add(bestBid.lp());
                    }
                }
            }
        }

        assertEquals(SimMarket.PAIRS.size(), books.size());
        crossed.forEach((symbol, times) -> assertTrue(times < millis / 100, symbol + " crossed for " + times + " ms"));
        assertTrue(crossed.values().stream().anyMatch(times -> times > 0), "a jump reaches the LPs one by one");
        assertTrue(different > 0.99 * looks, "different in " + different + " of " + looks);
        assertTrue(bestBidders.size() > 1, "only ever " + bestBidders);
    }

    @Test
    void aLongStallIsNotCaughtUpWith() {
        Publication publication = aeron.addPublication("aeron:ipc", 2);
        VendorSimAgent agent = agent(publication, RATE);
        now += TimeUnit.DAYS.toNanos(30);

        int ticks = runUntilIdle(agent);
        // A burst may be at the end of the time allowed, or not yet in it.
        assertEquals(RATE * VendorSimAgent.MAX_STALL_NANOS / TimeUnit.SECONDS.toNanos(1), ticks, 1);

        // It goes on as if nothing had happened.
        ticks = 0;
        for (int i = 0; i < 1_000; i++) {
            now += MILLI;
            ticks += runUntilIdle(agent);
        }
        assertEquals(RATE, ticks, 1);
    }

    @Test
    void everyTickCarriesTheTimeItWasSentAlsoAfterAStall() {
        List<Tick> ticks = new ArrayList<>();
        try (Feed feed = new Feed(RATE)) {
            for (long pause : new long[]{0, TimeUnit.SECONDS.toNanos(5), 0}) {
                now += pause;
                ticks.clear();
                feed.nextMilli(ticks::add);

                assertFalse(ticks.isEmpty());
                ticks.forEach(tick -> assertEquals(now, tick.sentAt()));
            }
        }
    }

    @Test
    void theExponentPutsThePointInTheRightPlace() {
        Map<String, Tick> latest = latestBySource(ticksOf(RATE, 50));

        for (String lp : SimMarket.LP_CODES) {
            assertEquals(1.085, latest.get("EURUSD" + lp).price(), 0.01);
            assertEquals(150.0, latest.get("USDJPY" + lp).price(), 1);
            assertEquals(162.75, latest.get("EURJPY" + lp).price(), 1);
        }
    }

    @Test
    void sendsOneTickPerDutyCycleAndNoFasterThanTheRate() {
        VendorSimAgent agent = agent(aeron.addPublication("aeron:ipc", 2), 1_000);
        assertEquals(0, agent.doWork(), "nothing is due yet");

        now += 20 * MILLI;
        for (int i = 0; i < 20; i++) {
            assertEquals(1, agent.doWork());
        }
        assertEquals(0, agent.doWork(), "the next tick is not due yet");
    }

    @Test
    void aDroppedTickStillUsesItsSequenceNumber() {
        Publication publication = aeron.addPublication("aeron:ipc", 2);
        VendorSimAgent agent = agent(publication, 1_000);
        now += 20 * MILLI;
        runUntilIdle(agent);
        assertEquals(0, sent.get());
        assertEquals(20, dropped.get());

        try (Subscription subscription = aeron.addSubscription("aeron:ipc", 2)) {
            while (!publication.isConnected() || !subscription.isConnected()) {
                Thread.onSpinWait();
            }
            now += 20 * MILLI;
            runUntilIdle(agent);
            assertEquals(20, sent.get());
            List<Tick> received = new ArrayList<>();
            poll(subscription, 20, received::add);

            assertEquals(20, received.getFirst().sequence());
        }
    }

    @Test
    void allocatesNothingOnceWarm() {
        ThreadMXBean threads = (ThreadMXBean) ManagementFactory.getThreadMXBean();
        try (Subscription subscription = aeron.addSubscription("aeron:ipc", 2);
             Publication publication = aeron.addPublication("aeron:ipc", 2)) {
            while (!publication.isConnected() || !subscription.isConnected()) {
                Thread.onSpinWait();
            }
            VendorSimAgent agent = agent(publication, RATE);
            runAndDiscard(agent, subscription, 1_000);
            long sentBefore = sent.get();
            long before = threads.getCurrentThreadAllocatedBytes();
            runAndDiscard(agent, subscription, 1_000);
            long allocated = threads.getCurrentThreadAllocatedBytes() - before;

            long ticks = sent.get() - sentBefore;
            assertEquals(RATE, ticks, 1);
            assertTrue(allocated < ticks, "allocated " + allocated + " bytes");
        }
    }

    private void runAndDiscard(VendorSimAgent agent, Subscription subscription, int millis) {
        for (int i = 0; i < millis; i++) {
            now += MILLI;
            for (int left = runWithoutDrops(agent); left > 0; ) {
                left -= subscription.poll((buffer, offset, length, header) -> { }, 100);
            }
        }
    }

    private static int runUntilIdle(VendorSimAgent agent) {
        int ticks = 0;
        while (agent.doWork() > 0) {
            ticks++;
        }
        return ticks;
    }

    /** For whoever goes on to wait for the ticks: one that was dropped would never come. */
    private int runWithoutDrops(VendorSimAgent agent) {
        int ticks = runUntilIdle(agent);
        assertEquals(0, dropped.get(), "ticks dropped");
        return ticks;
    }

    private VendorSimAgent agent(Publication publication, long ticksPerSecond) {
        return new VendorSimAgent(publication, 1L, () -> now, ticksPerSecond, sent, dropped);
    }

    private List<Tick> ticksOf(long ticksPerSecond, int millis) {
        List<Tick> ticks = new ArrayList<>();
        try (Feed feed = new Feed(ticksPerSecond)) {
            for (int i = 0; i < millis; i++) {
                feed.nextMilli(ticks::add);
            }
        }
        return ticks;
    }

    private static Map<String, Tick> latestBySource(List<Tick> ticks) {
        Map<String, Tick> latest = new HashMap<>();
        ticks.forEach(tick -> latest.put(tick.symbol() + tick.lp(), tick));
        return latest;
    }

    private static void poll(Subscription subscription, int count, Consumer<Tick> onTick) {
        MessageHeaderDecoder header = new MessageHeaderDecoder();
        VendorTickDecoder tick = new VendorTickDecoder();
        for (int left = count; left > 0; ) {
            left -= subscription.poll((buffer, offset, length, h) -> {
                tick.wrapAndApplyHeader(buffer, offset, header);
                long sequence = tick.sequence();
                long sentAt = tick.sendTimeNanos();
                String symbol = tick.symbol();
                String lp = tick.lpCode();
                int exponent = tick.exponent();
                VendorTickDecoder.BandsDecoder band = tick.bands().next();
                onTick.accept(new Tick(sequence, sentAt, symbol, lp, exponent, band.bidMantissa(),
                        band.askMantissa()));
            }, 100);
        }
    }

    /** The smallest band only. */
    private record Tick(long sequence, long sentAt, String symbol, String lp, int exponent, long bid, long ask) {
        double price() {
            return bid * Math.pow(10, exponent);
        }
    }

    /** An agent and its one listener. */
    private final class Feed implements AutoCloseable {
        private final Publication publication = aeron.addPublication("aeron:ipc", 1);
        private final Subscription subscription = aeron.addSubscription("aeron:ipc", 1);
        private final VendorSimAgent agent;

        Feed(long ticksPerSecond) {
            while (!publication.isConnected() || !subscription.isConnected()) {
                Thread.onSpinWait();
            }
            agent = agent(publication, ticksPerSecond);
        }

        void nextMilli(Consumer<Tick> onTick) {
            now += MILLI;
            poll(subscription, runWithoutDrops(agent), onTick);
        }

        @Override
        public void close() {
            subscription.close();
            publication.close();
        }
    }
}
