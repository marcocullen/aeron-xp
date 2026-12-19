package org.starquake.engine;

import com.sun.management.ThreadMXBean;
import io.aeron.Aeron;
import io.aeron.CommonContext;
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
import org.starquake.codec.ClientQuote;
import org.starquake.codec.LadderQuote;
import org.starquake.codec.VendorQuoteCodec;
import org.starquake.observe.EngineObserver;

import java.lang.management.ManagementFactory;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.starquake.engine.Quotes.band;
import static org.starquake.engine.Quotes.quote;

/**
 * What the observer is told. The clock moves on by one at every read, so each time below also says how often the clock
 * was read before it: twice per quote stored, four times per price.
 */
@Timeout(20)
class PricingAgentTimesTest {
    private static final long[] BANDS = {1, 5};

    private final UnsafeBuffer buffer = new UnsafeBuffer(ByteBuffer.allocateDirect(1024));
    private final VendorQuoteCodec codec = new VendorQuoteCodec();
    private final PricingCounters counters = new PricingCounters(new CountersManager(
            new UnsafeBuffer(ByteBuffer.allocateDirect(16 * 1024)),
            new UnsafeBuffer(ByteBuffer.allocateDirect(4 * 1024))));

    private final List<List<Long>> stored = new ArrayList<>();
    private final List<List<Long>> prices = new ArrayList<>();
    /** Since when the last book was due, and when its turn came. */
    private List<Long> book;
    private final List<Long> newestOnTheWire = new ArrayList<>();
    private QuotePublisher publisher = this::accept;
    private long now;

    private MediaDriver driver;
    private Aeron aeron;
    private Publication feed;
    private Subscription in;
    private PricingAgent agent;

    @BeforeEach
    void start() {
        driver = MediaDriver.launch(new MediaDriver.Context()
                .aeronDirectoryName(CommonContext.generateRandomDirName())
                .threadingMode(ThreadingMode.SHARED)
                .dirDeleteOnShutdown(true));
        aeron = Aeron.connect(new Aeron.Context().aeronDirectoryName(driver.aeronDirectoryName()));
        in = aeron.addSubscription("aeron:ipc", 1);
        feed = aeron.addPublication("aeron:ipc", 1);
        awaitConnected(feed, in);
        agent = agent(quote -> publisher.publish(quote), new EngineObserver() {
            @Override
            public void onQuoteStored(long feedSent, long read, long storedAt) {
                stored.add(List.of(feedSent, read, storedAt));
            }

            @Override
            public void onBookBuilt(long dueSince, long taken, long aggregated) {
                book = List.of(dueSince, taken);
            }

            @Override
            public void onPriceSent(long newestReceived, long oldestReceived, long heldSince, long started,
                                    long priced, long sent) {
                assertEquals(NOT_HELD, heldSince);
                prices.add(List.of(newestReceived, oldestReceived, book.get(0), book.get(1), started, priced, sent));
            }
        });
    }

    @AfterEach
    void stop() {
        aeron.close();
        driver.close();
    }

    @Test
    void timesEveryStageOfOneQuote() {
        send(received(1_000, quote(1, 1, band(1, 100, 110))));
        agent.doWork();

        assertEquals(List.of(List.of(1_007L, 1L, 2L)), stored);
        assertEquals(List.of(List.of(1_000L, 1_000L, 2L, 3L, 4L, 5L, 6L)), prices);
        assertEquals(List.of(1_000L), newestOnTheWire);
    }

    @Test
    void conflatedQuotesGiveTheNewestAndTheOldestWhateverOrderTheyCameIn() {
        // The third was resent by the feed handler, so it comes behind a newer one.
        send(received(1_010, quote(1, 1, band(1, 100, 110))));
        send(received(1_030, quote(1, 2, band(1, 100, 110))));
        send(received(1_005, quote(1, 3, band(1, 100, 110))));
        agent.doWork();

        assertEquals(3, stored.size());
        assertEquals(List.of(List.of(1_030L, 1_005L, 2L, 7L, 8L, 9L, 10L)), prices);
        assertEquals(List.of(1_030L), newestOnTheWire);
    }

    @Test
    void theTimesStartAgainAfterAPriceIsSent() {
        send(received(1_000, quote(1, 1, band(1, 100, 110))));
        agent.doWork();
        send(received(2_000, quote(1, 1, band(1, 101, 111))));
        agent.doWork();

        assertEquals(List.of(2_000L, 2_000L, 8L, 9L, 10L, 11L, 12L), prices.getLast());
    }

    @Test
    void aRefusedAttemptIsNotReportedAndItsWaitCarriesOver() {
        publisher = quote -> false;
        send(received(1_000, quote(1, 1, band(1, 100, 110))));
        agent.doWork(); // reads the clock 5 times: nothing was sent, so there is no sent time
        agent.doWork(); // and 3 more
        assertEquals(List.of(), prices);

        publisher = this::accept;
        send(received(2_000, quote(1, 1, band(1, 101, 111))));
        agent.doWork();

        assertEquals(List.of(List.of(2_000L, 1_000L, 2L, 11L, 12L, 13L, 14L)), prices);
        assertEquals(List.of(2_000L), newestOnTheWire);
    }

    @Test
    void aPriceThatThrewCarriesItsWaitOverToo() {
        publisher = quote -> {
            throw new IllegalStateException("bug");
        };
        send(received(1_000, quote(1, 1, band(1, 100, 110))));
        assertThrows(IllegalStateException.class, agent::doWork);

        publisher = this::accept;
        send(received(2_000, quote(1, 1, band(1, 101, 111))));
        agent.doWork();

        assertEquals(List.of(2_000L, 1_000L, 2L), prices.getFirst().subList(0, 3));
    }

    @Test
    void aPairGoingEmptyIsTimedLikeAnyOtherChange() {
        send(received(1_000, quote(1, 1, band(1, 100, 110))));
        agent.doWork();
        send(received(2_000, quote(1, 1)));
        agent.doWork();

        assertEquals(List.of(2_007L, 7L, 8L), stored.getLast());
        assertEquals(List.of(2_000L, 2_000L, 8L, 9L, 10L, 11L, 12L), prices.getLast());
        assertEquals(1, counters.emptyQuotes.get());
    }

    @Test
    void aWithdrawalWithNothingToRemoveLeavesNoTrace() {
        send(received(1_000, quote(1, 1)));
        agent.doWork();
        assertEquals(List.of(), stored);
        assertEquals(List.of(), prices);

        send(received(2_000, quote(1, 1, band(1, 100, 110))));
        agent.doWork();
        assertEquals(List.of(2_000L, 2_000L), prices.getFirst().subList(0, 2));
    }

    @Test
    void pairsKeepTheirOwnTimes() {
        send(received(1_000, quote(1, 1, band(1, 100, 110))));
        send(received(2_000, quote(2, 1, band(1, 200, 210))));
        agent.doWork();
        agent.doWork();

        assertEquals(List.of(1_000L, 1_000L, 2L), prices.get(0).subList(0, 3));
        assertEquals(List.of(2_000L, 2_000L, 4L), prices.get(1).subList(0, 3));
    }

    /** From the quote in the log to the client quote in the log, observed, with nothing left out. */
    @Test
    void allocatesNothingOnceWarm() {
        try (Subscription client = aeron.addSubscription("aeron:ipc", 2);
             Publication out = aeron.addPublication("aeron:ipc", 2)) {
            awaitConnected(out, client);
            CountingObserver observer = new CountingObserver();
            PricingAgent observed = agent(new AeronQuotePublisher(out, () -> ++now, counters), observer);
            LadderQuote quote = quote(1, 1, band(1, 100, 110), band(5, 99, 111));
            LadderQuote withdrawal = quote(1, 1);
            ThreadMXBean threads = (ThreadMXBean) ManagementFactory.getThreadMXBean();
            int iterations = 25_000;

            priceMany(observed, client, quote, withdrawal, iterations);
            long before = threads.getCurrentThreadAllocatedBytes();
            priceMany(observed, client, quote, withdrawal, iterations);
            long allocated = threads.getCurrentThreadAllocatedBytes() - before;

            assertTrue(allocated < iterations, "allocated " + allocated + " bytes");
            assertEquals(4L * iterations, observer.stored);
            assertEquals(4L * iterations, observer.sent);
        }
    }

    private void priceMany(PricingAgent observed, Subscription client, LadderQuote quote, LadderQuote withdrawal,
                           int times) {
        for (int i = 0; i < times; i++) {
            send(quote);
            observed.doWork();
            send(withdrawal);
            observed.doWork();
            while (client.poll((buffer, offset, length, header) -> { }, 10) > 0) {
                Thread.onSpinWait();
            }
        }
    }

    private PricingAgent agent(QuotePublisher to, EngineObserver observer) {
        return new PricingAgent(new ShardConfig(1, 1, 2), 3, BANDS,
                new PricingSteps(new BestPriceAggregator(BANDS.length), new PassThroughPricer(), to),
                () -> ++now, observer, counters, in);
    }

    private boolean accept(ClientQuote quote) {
        newestOnTheWire.add(quote.newestReceiveTimeNanos);
        return true;
    }

    /** The feed handler always sends 7 after it receives. */
    private static LadderQuote received(long time, LadderQuote quote) {
        quote.receiveTimeNanos = time;
        quote.sendTimeNanos = time + 7;
        return quote;
    }

    private void send(LadderQuote quote) {
        int length = codec.encode(quote, buffer, 0);
        while (feed.offer(buffer, 0, length) < 0) {
            Thread.onSpinWait();
        }
    }

    private static void awaitConnected(Publication publication, Subscription subscription) {
        while (!publication.isConnected() || !subscription.isConnected()) {
            Thread.onSpinWait();
        }
    }

    private static final class CountingObserver implements EngineObserver {
        private long stored;
        private long sent;

        @Override
        public void onQuoteStored(long feedSent, long read, long storedAt) {
            stored++;
        }

        @Override
        public void onBookBuilt(long dueSince, long taken, long aggregated) {
        }

        @Override
        public void onPriceSent(long newestReceived, long oldestReceived, long heldSince, long started, long priced,
                                long sentAt) {
            sent++;
        }
    }
}
