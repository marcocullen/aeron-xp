package org.starquake.engine;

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
import org.starquake.feed.FeedCounters;
import org.starquake.feed.FeedHandlerAgent;
import org.starquake.feed.Ticks;
import org.starquake.observe.EngineObserver;
import org.starquake.refdata.LpRegistry;
import org.starquake.refdata.PairRegistry;
import org.starquake.sbe.InstrumentType;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.starquake.engine.Quotes.band;
import static org.starquake.engine.Quotes.quote;

@Timeout(20)
class PricingAgentTest {
    private static final long[] BANDS = {1, 5};

    private final UnsafeBuffer buffer = new UnsafeBuffer(ByteBuffer.allocateDirect(1024));
    private final PricingCounters counters = new PricingCounters(countersManager());
    private final VendorQuoteCodec codec = new VendorQuoteCodec();

    /** Each client quote sent, as pairId:bid/ask of the smallest band, or pairId:none. */
    private final List<String> sent = new ArrayList<>();
    /** The configRevision of each client quote sent, in order. */
    private final List<Long> sentRevisions = new ArrayList<>();
    private QuotePublisher publisher = this::record;
    private Aggregator aggregator = new BestPriceAggregator(BANDS.length);

    private MediaDriver driver;
    private Aeron aeron;
    private Publication feedA;
    private Publication feedB;
    private PricingAgent agent;

    @BeforeEach
    void start() {
        driver = MediaDriver.launch(new MediaDriver.Context()
                .aeronDirectoryName(CommonContext.generateRandomDirName())
                .threadingMode(ThreadingMode.SHARED)
                .dirDeleteOnShutdown(true));
        aeron = Aeron.connect(new Aeron.Context().aeronDirectoryName(driver.aeronDirectoryName()));
        Subscription inA = aeron.addSubscription("aeron:ipc", 1);
        Subscription inB = aeron.addSubscription("aeron:ipc", 2);
        feedA = aeron.addPublication("aeron:ipc", 1);
        feedB = aeron.addPublication("aeron:ipc", 2);
        agent = new PricingAgent(new ShardConfig(1, 1, 2), LpRegistry.DEFAULT.maxLpId(), BANDS,
                new PricingSteps((quotes, slot, into) -> aggregator.aggregate(quotes, slot, into),
                        new PassThroughPricer(), quote -> publisher.publish(quote)),
                () -> {
                    throw new AssertionError("nobody is observing, so the clock must not be read");
                }, EngineObserver.NONE, counters, inA, inB);
        awaitConnected(feedA);
        awaitConnected(feedB);
        // A publication can be connected before the subscription has its image, and a poll would then find nothing.
        while (!inA.isConnected() || !inB.isConnected()) {
            Thread.onSpinWait();
        }
    }

    @AfterEach
    void stop() {
        aeron.close();
        driver.close();
    }

    @Test
    void pricesAQuoteInTheCycleThatReadsIt() {
        send(feedA, quote(1, 1, band(1, 100, 110)));

        assertTrue(agent.doWork() > 0);

        assertEquals(List.of("1:100/110"), sent);
    }

    @Test
    void pricesABurstForOnePairOncePerCycleAndEndsOnTheLatest() {
        int quotes = 10 * PricingAgent.FRAGMENT_LIMIT;
        for (int i = 1; i <= quotes; i++) {
            send(feedA, quote(1, 1, band(1, i, i + 10)));
        }

        runUntilIdle();

        assertEquals(10, sent.size());
        assertEquals("1:" + quotes + "/" + (quotes + 10), sent.getLast());
        assertEquals(quotes, counters.accepted.get());
        assertEquals(quotes - 10, counters.conflated.get());
        assertEquals(10, counters.booksTaken.get());
    }

    @Test
    void aBusyPairDoesNotHoldUpAnother() {
        send(feedA, quote(1, 1, band(1, 100, 110)));
        send(feedA, quote(2, 1, band(1, 200, 210)));
        for (int i = 0; i < 3 * PricingAgent.FRAGMENT_LIMIT; i++) {
            send(feedA, quote(1, 1, band(1, 101, 111)));
        }

        agent.doWork();
        agent.doWork();

        assertEquals(List.of("1:101/111", "2:200/210"), sent);
    }

    @Test
    void combinesLpsAcrossFeedsAndKeepsOneLpOnTwoFeedsApart() {
        List<Integer> feeds = new ArrayList<>();
        Aggregator best = aggregator;
        aggregator = (quotes, slot, into) -> {
            best.aggregate(quotes, slot, into);
            feeds.add(into.bidFeeds[0]);
            feeds.add(into.askFeeds[0]);
        };
        send(feedA, quote(1, 2, band(1, 101, 112)));
        send(feedB, quote(1, 2, band(1, 100, 110)));

        runUntilIdle();

        assertEquals(List.of("1:101/110"), sent);
        assertEquals(List.of(0, 1), feeds);
    }

    @Test
    void aggregatesOnlyThePairBeingPriced() {
        List<Integer> slots = new ArrayList<>();
        Aggregator best = aggregator;
        aggregator = (quotes, slot, into) -> {
            slots.add(slot);
            best.aggregate(quotes, slot, into);
        };
        for (int i = 0; i < 10; i++) {
            send(feedA, quote(1, 1, band(1, 100, 110)));
            send(feedA, quote(2, 1, band(1, 200, 210)));
        }

        runUntilIdle();

        assertEquals(List.of(0, 1), slots);
    }

    @Test
    void offersARefusedPairAgainWithTheLatestPrice() {
        publisher = quote -> false;
        send(feedA, quote(1, 1, band(1, 100, 110)));
        agent.doWork();
        assertEquals(0, agent.doWork());
        assertEquals(2, counters.booksRefused.get());

        send(feedA, quote(1, 1, band(1, 105, 115)));
        publisher = this::record;
        runUntilIdle();

        assertEquals(List.of("1:105/115"), sent);
    }

    @Test
    void aPairWhosePricingThrowsDoesNotBlockTheNext() {
        publisher = quote -> {
            if (quote.pairId == 1) {
                throw new IllegalStateException("pricing bug");
            }
            return record(quote);
        };
        send(feedA, quote(1, 1, band(1, 100, 110)));
        send(feedA, quote(2, 1, band(1, 200, 210)));

        assertThrows(IllegalStateException.class, agent::doWork);
        runUntilIdle();

        assertEquals(List.of("2:200/210"), sent);
    }

    @Test
    void aWithdrawalOrAQuoteWeCannotUseRemovesTheSourcesPrice() {
        send(feedA, quote(1, 1, band(1, 101, 109)));
        send(feedA, quote(1, 2, band(1, 100, 110)));
        runUntilIdle();
        send(feedA, quote(1, 1, band(1, 0, 109)));
        runUntilIdle();
        send(feedA, quote(1, 2));
        runUntilIdle();

        assertEquals(List.of("1:101/109", "1:100/110", "1:none"), sent);
        assertEquals(2, counters.withdrawn.get());
        assertEquals(1, counters.badLevel.get());

        // There is nothing left to withdraw, so nothing to price.
        send(feedA, quote(1, 2));
        runUntilIdle();
        assertEquals(3, sent.size());
        assertEquals(2, counters.withdrawn.get());
    }

    @Test
    void countsAndDropsWhatItCannotUse() {
        LadderQuote forward = quote(1, 1, band(1, 100, 110));
        forward.instrumentType = InstrumentType.FORWARD;

        send(feedA, quote(3, 1, band(1, 100, 110)));
        offer(feedA, 4);
        send(feedA, quote(1, 0, band(1, 100, 110)));
        send(feedA, quote(1, LpRegistry.DEFAULT.maxLpId() + 1, band(1, 100, 110)));
        send(feedA, quote(1, 65_535, band(1, 100, 110)));
        send(feedA, forward);
        send(feedA, quote(1, 1, band(0, 100, 110)));
        send(feedA, quote(1, 1, band(1, 100, 110), band(2, 100, -1)));
        runUntilIdle();

        assertEquals(8, counters.received.get());
        assertEquals(1, counters.notOwned.get());
        assertEquals(1, counters.malformed.get());
        assertEquals(3, counters.unknownLp.get());
        assertEquals(1, counters.notSpot.get());
        assertEquals(2, counters.badLevel.get());
        assertEquals(0, counters.accepted.get());
        assertEquals(0, counters.withdrawn.get());
        assertEquals(List.of(), sent);
    }

    @Test
    void leavesOutACrossedBandAndCountsWhatWasSentOnly() {
        publisher = quote -> false;
        // LP 2 bids above LP 1's ask for 1, and neither quotes 5.
        send(feedA, quote(1, 1, band(1, 100, 110)));
        send(feedA, quote(1, 2, band(1, 120, 130)));
        agent.doWork();
        agent.doWork();
        assertEquals(0, counters.bandsCrossed.get());

        publisher = this::record;
        agent.doWork();

        assertEquals(List.of("1:none"), sent);
        assertEquals(1, counters.bandsCrossed.get());
        assertEquals(1, counters.bandsMissing.get());
        assertEquals(1, counters.emptyQuotes.get());
    }

    @Test
    void aBadTickFromTheVendorRemovesThePriceAllTheWayThrough() {
        try (Subscription vendorIn = aeron.addSubscription("aeron:ipc", 3);
             Publication vendor = aeron.addPublication("aeron:ipc", 3)) {
            FeedHandlerAgent feedHandler = new FeedHandlerAgent(1, vendorIn, feedA, PairRegistry.DEFAULT,
                    LpRegistry.DEFAULT, () -> 0, new FeedCounters(countersManager()));
            awaitConnected(vendor);
            while (!vendorIn.isConnected()) {
                Thread.onSpinWait();
            }
            Ticks good = new Ticks();
            Ticks zeroBid = new Ticks();
            zeroBid.bid = 0;
            Ticks noBands = new Ticks();
            noBands.bands = 0;

            for (Ticks ticks : List.of(good, zeroBid, good, noBands)) {
                int length = ticks.encode(buffer);
                while (vendor.offer(buffer, 0, length) < 0) {
                    Thread.onSpinWait();
                }
                while (feedHandler.doWork() == 0) {
                    Thread.onSpinWait();
                }
                runUntilIdle();
            }

            assertEquals(List.of("1:108498000/108502000", "1:none", "1:108498000/108502000", "1:none"), sent);
        }
    }

    /**
     * Review finding A3: nothing on main ever sets configRevision, so every quote on the wire carries the placeholder 0.
     * The walkthrough once claimed the quote carried the revision it was priced with; section 5 of it says the config
     * path is unused, which is the truth this test pins.
     */
    @Test
    void everyQuoteCarriesThePlaceholderRevisionUntilThereAreTiers() {
        send(feedA, quote(1, 1, band(1, 100, 110)));
        runUntilIdle();

        assertEquals(List.of(0L), sentRevisions);
    }

    /**
     * Review finding C9: a quote too small for every band counts as tooSmall, but the pair is marked anyway, so an
     * empty book is built and sent for a source that never had a price. Harmless, but it is one wasted book per
     * useless quote, and the counter alone does not show it.
     */
    @Test
    void aQuoteTooSmallForEveryBandStillPricesAnEmptyBook() {
        try (Subscription in = aeron.addSubscription("aeron:ipc", 4);
             Publication feed = aeron.addPublication("aeron:ipc", 4)) {
            PricingCounters bigCounters = new PricingCounters(countersManager());
            PricingAgent bigBands = new PricingAgent(new ShardConfig(1, 1, 2), LpRegistry.DEFAULT.maxLpId(),
                    new long[] {1_000_000},
                    new PricingSteps(new BestPriceAggregator(1), new PassThroughPricer(), quote -> record(quote)),
                    () -> 0, EngineObserver.NONE, bigCounters, in);
            awaitConnected(feed);
            while (!in.isConnected()) {
                Thread.onSpinWait();
            }

            // Volume above zero, so it passes the level checks, but below the only band.
            send(feed, quote(1, 1, band(500_000, 100, 110)));
            while (bigBands.doWork() > 0) {
                Thread.onSpinWait();
            }

            assertEquals(1, bigCounters.tooSmall.get());
            assertEquals(1, bigCounters.booksTaken.get());
            assertEquals(1, bigCounters.emptyQuotes.get());
            assertTrue(sent.contains("1:none"));
        }
    }

    private boolean record(ClientQuote quote) {
        sent.add(quote.pairId + ":" + (quote.bandCount > 0 ? quote.bids[0] + "/" + quote.asks[0] : "none"));
        sentRevisions.add(quote.configRevision);
        return true;
    }

    private void send(Publication feed, LadderQuote quote) {
        offer(feed, codec.encode(quote, buffer, 0));
    }

    /** Offers the first {@code length} bytes of the buffer. Over IPC they can be polled as soon as this returns. */
    private void offer(Publication feed, int length) {
        while (feed.offer(buffer, 0, length) < 0) {
            Thread.onSpinWait();
        }
    }

    private void runUntilIdle() {
        while (agent.doWork() > 0) {
            Thread.onSpinWait();
        }
    }

    private static void awaitConnected(Publication publication) {
        while (!publication.isConnected()) {
            Thread.onSpinWait();
        }
    }

    private static CountersManager countersManager() {
        return new CountersManager(
                new UnsafeBuffer(ByteBuffer.allocateDirect(16 * 1024)),
                new UnsafeBuffer(ByteBuffer.allocateDirect(4 * 1024)));
    }
}
