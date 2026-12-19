package org.starquake.engine;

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
import org.starquake.codec.ClientQuote;
import org.starquake.codec.LadderQuote;
import org.starquake.codec.SendReason;
import org.starquake.codec.VendorQuoteCodec;
import org.starquake.config.TierConfig;
import org.starquake.feed.FeedCounters;
import org.starquake.feed.FeedHandlerAgent;
import org.starquake.feed.Ticks;
import org.starquake.observe.EngineObserver;
import org.starquake.refdata.ClientTier;
import org.starquake.refdata.LpRegistry;
import org.starquake.refdata.PairRegistry;
import org.starquake.sbe.InstrumentType;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.starquake.engine.Quotes.quote;
import static org.starquake.refdata.ClientTier.BRONZE;
import static org.starquake.refdata.ClientTier.GOLD;
import static org.starquake.refdata.ClientTier.HOUSE;
import static org.starquake.refdata.ClientTier.PLATINUM;
import static org.starquake.refdata.ClientTier.SILVER;

@Timeout(20)
class PricingAgentTest {
    private static final long[] BANDS = {1, 5};
    private static final long TICK = 1_000;
    private static final int YEN = 3;
    private static final long YEN_TICK = 100_000;
    private static final long MILLI = 1_000_000;
    /** Of one feed. */
    private static final int MOST_PER_CYCLE = PricingAgent.MAX_ROUNDS * PricingAgent.FRAGMENT_LIMIT;

    private final UnsafeBuffer buffer = new UnsafeBuffer(ByteBuffer.allocateDirect(1024));
    private final PricingCounters counters = new PricingCounters(countersManager());
    private final VendorQuoteCodec codec = new VendorQuoteCodec();

    private final FakeConfigs configs = new FakeConfigs();

    /** Each quote sent to {@link #watched}, as pairId:bid/ask in ticks of the smallest band, or pairId:none. */
    private final List<String> sent = new ArrayList<>();
    /** Why each of them was sent. */
    private final List<SendReason> reasons = new ArrayList<>();
    /** Every quote sent, to any tier, as tier:pairId. */
    private final List<String> sentToAll = new ArrayList<>();
    private ClientTier watched = PLATINUM;
    private QuotePublisher publisher = this::record;
    private long now = -5_000_000_000L;
    private Aggregator aggregator = new BestPriceAggregator(BANDS.length);

    private MediaDriver driver;
    private Aeron aeron;
    private Subscription inA;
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
        inA = aeron.addSubscription("aeron:ipc", 1);
        Subscription inB = aeron.addSubscription("aeron:ipc", 2);
        feedA = aeron.addPublication("aeron:ipc", 1);
        feedB = aeron.addPublication("aeron:ipc", 2);
        List<QuotePublisher> publishers = new ArrayList<>();
        for (ClientTier tier : ClientTier.values()) {
            publishers.add(quote -> {
                assertEquals(tier.id, quote.tierId);
                return publisher.publish(quote);
            });
        }
        agent = new PricingAgent(new ShardConfig(1, 1, 2, YEN), PairRegistry.DEFAULT,
                LpRegistry.DEFAULT.maxLpId(), BANDS,
                new PricingSteps((quotes, slot, into) -> aggregator.aggregate(quotes, slot, into), configs, publishers),
                () -> now, EngineObserver.NONE, counters, inA, inB);
        awaitConnected(feedA);
        awaitConnected(feedB);
        // A publication can be connected before the subscription has its image, and a poll would then find nothing.
        while (!inA.isConnected() || !inB.isConnected()) {
            Thread.onSpinWait();
        }
        configure(1, PLATINUM, config -> { });
        configure(2, PLATINUM, config -> { });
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
    void pricesABurstForOnePairOnceFromTheLatest() {
        long before = counters.booksTaken.get();
        int quotes = (PricingAgent.MAX_ROUNDS - 1) * PricingAgent.FRAGMENT_LIMIT + 1;
        for (int i = 1; i <= quotes; i++) {
            send(feedA, quote(1, 1, band(1, i, i + 10)));
        }

        runUntilIdle();

        assertEquals(List.of("1:" + quotes + "/" + (quotes + 10)), sent);
        assertEquals(quotes, counters.accepted.get());
        assertEquals(quotes - 1, counters.conflated.get());
        assertEquals(1, counters.booksTaken.get() - before);
    }

    @Test
    void aBurstLargerThanTheBoundIsPricedOncePerCycleAndEndsOnTheLatest() {
        int quotes = 3 * MOST_PER_CYCLE;
        for (int i = 1; i <= quotes; i++) {
            send(feedA, quote(1, 1, band(1, i, i + 10)));
        }

        runUntilIdle();

        assertEquals(List.of(MOST_PER_CYCLE, 2 * MOST_PER_CYCLE, quotes).stream()
                .map(bid -> "1:" + bid + "/" + (bid + 10)).toList(), sent);
    }

    @Test
    void aBusyFeedCannotUseUpTheBoundOfAnother() {
        for (int i = 1; i <= 2 * MOST_PER_CYCLE; i++) {
            send(feedA, quote(1, 1, band(1, i, i + 10)));
        }
        for (int i = 1; i <= MOST_PER_CYCLE; i++) {
            send(feedB, quote(2, 1, band(1, i, i + 10)));
        }

        agent.doWork();
        assertEquals(2 * MOST_PER_CYCLE, counters.received.get());
        agent.doWork();

        assertEquals("2:" + MOST_PER_CYCLE + "/" + (MOST_PER_CYCLE + 10), sent.getLast());
    }

    /** Its interval is long over, so the first change goes at once. That must not be the oldest of a backlog. */
    @Test
    void afterAQuietSpellTheNewestOfABacklogIsSentNotHeld() {
        configure(1, PLATINUM, config -> config.intervalMicros = 100_000);
        now += 150 * MILLI;
        for (int i = 1; i <= 200; i++) {
            send(feedA, quote(1, 1, band(1, 100_000 + i, 100_010 + i)));
        }
        agent.doWork();

        assertEquals(List.of("1:100200/100210"), sent);
        assertEquals(0, counters.held[PLATINUM.id].get());
        assertEquals(0, counters.readBoundReached.get());
        assertEquals(0, agent.doWork());
    }

    /** A poll stops at the end of a term, so it can return less than the limit, or nothing, with more waiting. */
    @Test
    void everyPriceHoldsTheNewestQuoteAlsoAcrossTheEndOfATerm() {
        try (Publication small = aeron.addExclusivePublication("aeron:ipc?term-length=64k", 1)) {
            while (inA.imageCount() < 2) {
                Thread.onSpinWait();
            }
            int bid = 100;
            for (int i = 0; i < 3_000; i++) {
                for (int backlog = 1 + i % 100; backlog > 0; backlog--) {
                    // With two bands the messages do not fill a term exactly, so it ends in padding.
                    send(small, quote(1, 1, band(1, ++bid, bid + 10), band(5, bid, bid + 10)));
                }
                sent.clear();
                agent.doWork();
                assertEquals(List.of("1:" + bid + "/" + (bid + 10)), sent, "backlog " + i);
            }
        }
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

    /**
     * Known defect, not wanted behaviour: change this test when it is fixed. A source is known by its subscription and
     * LP, and the feed id in the message is not read. So two feed handlers on one subscription share a source.
     */
    @Test
    void knownDefectTwoFeedsOnOneSubscriptionReplaceEachOther() {
        LadderQuote fromFeedOne = quote(1, 1, band(1, 100, 110));
        fromFeedOne.feedId = 1;
        LadderQuote fromFeedTwo = quote(1, 1, band(1, 90, 120));
        fromFeedTwo.feedId = 2;
        LadderQuote withdrawnByFeedTwo = quote(1, 1);
        withdrawnByFeedTwo.feedId = 2;

        for (LadderQuote quote : List.of(fromFeedOne, fromFeedTwo, withdrawnByFeedTwo)) {
            send(feedA, quote);
            runUntilIdle();
        }

        // Feed one's 100/110 never went away, so all three should be 1:100/110, or not sent again.
        assertEquals(List.of("1:100/110", "1:90/120", "1:none"), sent);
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
        assertEquals(1, counters.booksRefused.get());
        now += TierThrottle.RETRY_NANOS;
        assertEquals(0, agent.doWork());
        assertEquals(2, counters.booksRefused.get());

        send(feedA, quote(1, 1, band(1, 105, 115)));
        now += TierThrottle.RETRY_NANOS;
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

        // It is tried again a second later, if no quote comes first.
        publisher = this::record;
        now += TierThrottle.REFRESH_NANOS;
        runUntilIdle();
        assertTrue(sent.contains("1:100/110"));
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
        assertEquals(List.of(SendReason.INTERVAL, SendReason.INTERVAL, SendReason.WITHDRAWAL), reasons);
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

        send(feedA, quote(4, 1, band(1, 100, 110)));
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
        send(feedA, quote(1, 1, band(1, 100, 110)));
        runUntilIdle();
        long missing = counters.bandsMissing.get();
        long empty = counters.emptyQuotes.get();

        publisher = quote -> false;
        // LP 2 bids above LP 1's ask for 1, and neither quotes 5.
        send(feedA, quote(1, 2, band(1, 120, 130)));
        agent.doWork();
        assertEquals(1, counters.booksRefused.get());
        assertEquals(0, counters.bandsCrossed.get());

        publisher = this::record;
        now += TierThrottle.RETRY_NANOS;
        agent.doWork();

        assertEquals(List.of("1:100/110", "1:none"), sent);
        assertEquals(1, counters.bandsCrossed.get());
        assertEquals(missing + 1, counters.bandsMissing.get());
        assertEquals(empty + 1, counters.emptyQuotes.get());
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

            assertEquals(List.of("1:108498/108502", "1:none", "1:108498/108502", "1:none"), sent);
        }
    }

    @Test
    void aCellNobodyHasConfiguredIsNeverSentAnything() {
        send(feedA, quote(YEN, 1, band(1, 100, 110)));
        runUntilIdle();
        now += 2 * TierThrottle.REFRESH_NANOS;
        publisher = quote -> {
            assertTrue(quote.pairId != YEN && quote.tierId == PLATINUM.id);
            return true;
        };
        runUntilIdle();

        // Its first configuration brings the price that was there all along.
        publisher = this::record;
        configs.change(YEN, PLATINUM, config -> { });
        runUntilIdle();
        assertEquals(List.of(YEN + ":1/2"), sent);
        assertEquals(List.of(SendReason.CONFIG), reasons);
    }

    @Test
    void aChangeForAPairOfAnotherShardIsIgnored() {
        // The configuration holds every pair there is, whoever owns it.
        for (int pairId : new int[] {4, PairRegistry.DEFAULT.maxPairId()}) {
            configs.change(pairId, PLATINUM, config -> { });
        }
        configs.change(2, PLATINUM, config -> { });
        runUntilIdle();
        now += TierThrottle.REFRESH_NANOS;
        runUntilIdle();

        assertEquals(List.of("2:none", "1:none", "2:none"), sent);
    }

    @Test
    void buildsTheBookOnceAndPricesEachTierWithItsOwnSettings() {
        List<Integer> slots = new ArrayList<>();
        Aggregator best = aggregator;
        aggregator = (quotes, slot, into) -> {
            slots.add(slot);
            best.aggregate(quotes, slot, into);
        };
        TierConfig[] set = new TierConfig[ClientTier.COUNT];
        for (ClientTier tier : ClientTier.values()) {
            set[tier.id] = configure(1, tier, config -> config.markupTicks[0] = 10 * tier.id);
        }
        slots.clear();
        long[] before = sentCounts();
        List<String> shown = new ArrayList<>();
        publisher = quote -> {
            assertEquals(1, quote.pairId);
            assertEquals(set[quote.tierId].revision, quote.configRevision);
            assertEquals(1_234, quote.newestReceiveTimeNanos);
            shown.add(ClientTier.of(quote.tierId) + " " + quote.bids[0] / TICK + "/" + quote.asks[0] / TICK);
            return true;
        };
        LadderQuote quote = quote(1, 1, band(1, 100, 110));
        quote.receiveTimeNanos = 1_234;
        send(feedA, quote);
        agent.doWork();

        // House last: nobody trades on it.
        assertEquals(List.of("PLATINUM 90/120", "GOLD 80/130", "SILVER 70/140", "BRONZE 60/150", "HOUSE 100/110"),
                shown);
        assertEquals(List.of(0), slots);
        for (ClientTier tier : ClientTier.values()) {
            assertEquals(before[tier.id] + 1, counters.sent[tier.id].get(), tier.label);
        }
    }

    @Test
    void aHeldPriceGoesOutByItselfWhenItsIntervalIsOver() {
        configure(1, PLATINUM, config -> config.intervalMicros = 5_000);
        send(feedA, quote(1, 1, band(1, 100, 110)));
        runUntilIdle();
        send(feedA, quote(1, 1, band(1, 101, 111)));
        runUntilIdle();
        assertEquals(List.of(), sent);
        assertEquals(2, counters.held[PLATINUM.id].get());

        now += 5 * MILLI - 1;
        assertEquals(0, agent.doWork());
        now += 1;
        runUntilIdle();

        assertEquals(List.of("1:101/111"), sent);
        assertEquals(List.of(SendReason.INTERVAL), reasons);
    }

    @Test
    void aReleasedPriceIsMadeFromTheNewestQuoteEvenWithABacklog() {
        configure(1, PLATINUM, config -> config.intervalMicros = 5_000);
        send(feedA, quote(1, 1, band(1, 100, 110)));
        runUntilIdle();

        int backlog = MOST_PER_CYCLE;
        for (int i = 1; i <= backlog; i++) {
            send(feedA, quote(1, 1, band(1, 100 + i, 110 + i)));
        }
        now += 5 * MILLI;
        agent.doWork();
        assertEquals(List.of("1:" + (100 + backlog) + "/" + (110 + backlog)), sent);
        // It was priced before its turn, so it does not get another.
        assertEquals(0, agent.doWork());
    }

    @Test
    void aBacklogWithNoEndDoesNotKeepAPriceBack() {
        configure(1, PLATINUM, config -> config.intervalMicros = 5_000);
        send(feedA, quote(1, 1, band(1, 100, 110)));
        runUntilIdle();
        int backlog = 3 * MOST_PER_CYCLE;
        for (int i = 1; i <= backlog; i++) {
            send(feedA, quote(1, 1, band(1, 100 + i, 110 + i)));
        }
        now += 5 * MILLI;
        agent.doWork();

        assertEquals(1, sent.size());
        assertEquals(MOST_PER_CYCLE, counters.received.get() - 1);
        assertEquals(1, counters.readBoundReached.get());
    }

    @Test
    void aBreakoutSkipsTheWaitForTheTierThatAsksForItOnly() {
        for (ClientTier tier : List.of(GOLD, BRONZE)) {
            configure(YEN, tier, config -> {
                config.intervalMicros = 100_000;
                config.breakoutMilliBps = tier == GOLD ? 100 : 100_000;
                config.breakoutFloorMicros = 2_000;
            });
        }
        watched = GOLD;
        // 150.123 / 150.135: a tenth of a basis point of its mid is one and a half ticks.
        send(feedA, yenQuote(150_123, 150_135));
        now += 100 * MILLI;
        runUntilIdle();
        now += 2 * MILLI;
        send(feedA, yenQuote(150_124, 150_136));
        runUntilIdle();
        send(feedA, yenQuote(150_125, 150_137));
        runUntilIdle();

        assertEquals(List.of(YEN + ":150123/150135", YEN + ":150125/150137"), sent);
        assertEquals(List.of(SendReason.INTERVAL, SendReason.BREAKOUT), reasons);
        assertEquals(1, counters.breakouts[GOLD.id].get());
        assertEquals(0, counters.breakouts[BRONZE.id].get());
        assertEquals(1, counters.held[GOLD.id].get());
        assertEquals(2, counters.held[BRONZE.id].get());
    }

    @Test
    void theMidOfABandThatIsCrossedStillCountsForABreakout() {
        configure(1, PLATINUM, config -> {
            config.intervalMicros = 100_000;
            config.breakoutMilliBps = 1_000;
        });
        now += 100 * MILLI;
        send(feedA, quote(1, 1, band(1, 100_000, 100_010), band(5, 99_990, 100_020)));
        send(feedA, quote(1, 2, band(1, 100_015, 100_025)));
        runUntilIdle();
        now += MILLI;
        // Only the crossed band moves, by 4 basis points. The band that is shown stays where it was.
        send(feedA, quote(1, 2, band(1, 100_095, 100_105)));
        runUntilIdle();

        assertEquals(List.of("1:99990/100020", "1:99990/100020"), sent);
        assertEquals(List.of(SendReason.INTERVAL, SendReason.BREAKOUT), reasons);
    }

    @Test
    void aHeldChangeIsCountedOnceHoweverOftenAnotherTierIsReleased() {
        configure(1, PLATINUM, config -> config.intervalMicros = 5_000);
        configure(1, BRONZE, config -> config.intervalMicros = 100_000);
        send(feedA, quote(1, 1, band(1, 100, 110)));
        runUntilIdle();
        now += 5 * MILLI;
        runUntilIdle();

        assertEquals(List.of("1:100/110"), sent);
        assertEquals(1, counters.held[PLATINUM.id].get());
        assertEquals(1, counters.held[BRONZE.id].get());
    }

    @Test
    void aConfigChangeGoesOutAtOnceWithTheQuoteThatWasHeld() {
        configure(1, PLATINUM, config -> config.intervalMicros = 5_000);
        send(feedA, quote(1, 1, band(1, 100, 110)));
        runUntilIdle();
        now += MILLI;
        configs.change(1, PLATINUM, config -> config.skewTicks = 3);
        runUntilIdle();
        assertEquals(List.of("1:103/113"), sent);
        assertEquals(List.of(SendReason.CONFIG), reasons);

        // That quote has been sent now, so nothing is due when the interval is over.
        now += 5 * MILLI;
        runUntilIdle();
        assertEquals(1, sent.size());
    }

    @Test
    void aTierThatIsSwitchedOffIsToldToStopAndThenOnlyRefreshedUntilItIsOnAgain() {
        send(feedA, quote(1, 1, band(1, 100, 110)));
        runUntilIdle();
        configs.change(1, PLATINUM, config -> config.enabled = false);
        runUntilIdle();
        send(feedA, quote(1, 1, band(1, 101, 111)));
        runUntilIdle();
        assertEquals(List.of("1:100/110", "1:none"), sent);
        assertEquals(0, counters.held[PLATINUM.id].get());

        now += TierThrottle.REFRESH_NANOS;
        runUntilIdle();
        configs.change(1, PLATINUM, config -> config.enabled = true);
        runUntilIdle();

        sent.remove("2:none");
        assertEquals(List.of("1:100/110", "1:none", "1:none", "1:101/111"), sent);
        assertEquals(SendReason.CONFIG, reasons.getLast());
    }

    @Test
    void aQuietPairIsRepeatedEverySecond() {
        send(feedA, quote(1, 1, band(1, 100, 110)));
        runUntilIdle();
        sent.clear();
        reasons.clear();
        for (int i = 0; i < 3; i++) {
            now += TierThrottle.REFRESH_NANOS - 1;
            assertEquals(0, agent.doWork());
            now += 1;
            runUntilIdle();
        }

        assertEquals(3, sent.stream().filter("1:100/110"::equals).count());
        assertEquals(3, sent.stream().filter("2:none"::equals).count());
        assertEquals(Collections.nCopies(6, SendReason.REFRESH), reasons);
    }

    @Test
    void aTierThatIsRefusedDoesNotHoldUpTheOthers() {
        configure(1, GOLD, config -> { });
        configure(1, HOUSE, config -> { });
        publisher = quote -> quote.tierId != GOLD.id && record(quote);
        for (int i = 0; i < 10; i++) {
            send(feedA, quote(1, 1, band(1, 100 + i, 110 + i)));
            agent.doWork();
        }
        assertEquals(10, sent.size());
        assertEquals(10, Collections.frequency(sentToAll, "HOUSE:1"));
        // Within the millisecond it was tried only once.
        assertEquals(1, counters.booksRefused.get());

        watched = GOLD;
        sent.clear();
        publisher = this::record;
        now += TierThrottle.RETRY_NANOS;
        runUntilIdle();
        assertEquals(List.of("1:109/119"), sent);
        assertEquals(0, counters.held[GOLD.id].get());
    }

    @Test
    void aStreamOfChangedPairsDoesNotKeepAReleaseWaitingNorTheOtherWayRound() {
        configure(YEN, PLATINUM, config -> config.intervalMicros = 5_000);
        send(feedA, yenQuote(100, 110));
        runUntilIdle();
        now += 5 * MILLI;

        // There is always a changed pair, and from here on always a release that is due as well.
        publisher = quote -> {
            record(quote);
            return quote.pairId != YEN;
        };
        int cycles = 100;
        for (int i = 0; i < cycles; i++) {
            send(feedA, quote(1, 1, band(1, 100 + i, 110 + i)));
            send(feedA, quote(2, 1, band(1, 100 + i, 110 + i)));
            agent.doWork();
            now += TierThrottle.RETRY_NANOS;
        }

        for (int pairId : new int[] {1, 2, YEN}) {
            int turns = Collections.frequency(sentToAll, "PLATINUM:" + pairId);
            assertTrue(turns >= cycles / 4, "pair " + pairId + " had " + turns + " turns");
        }
    }

    @Test
    void overALongRunEachTierGetsItsOwnRate() {
        int[] intervals = {250_000, 5_000, 10_000, 25_000, 100_000};
        for (ClientTier tier : ClientTier.values()) {
            configure(1, tier, config -> config.intervalMicros = intervals[tier.id]);
        }
        long[] before = sentCounts();
        // 20 seconds of ticks, at a step that fits no interval, so that every price is a little late.
        long started = now;
        LadderQuote quote = quote(1, 1, band(1, 100, 110));
        while (now - started < 20_010 * MILLI) {
            now += 37_300;
            send(feedA, quote);
            agent.doWork();
        }

        for (ClientTier tier : ClientTier.values()) {
            double expected = 20_000_000.0 / intervals[tier.id];
            assertEquals(expected, counters.sent[tier.id].get() - before[tier.id], 0.01 * expected, tier.label);
        }
        assertEquals(0, counters.breakouts[SILVER.id].get());
    }

    /** Sets it, lets its first price go, and forgets that. */
    private TierConfig configure(int pairId, ClientTier tier, Consumer<TierConfig> edit) {
        TierConfig config = configs.change(pairId, tier, edit);
        runUntilIdle();
        sent.clear();
        reasons.clear();
        sentToAll.clear();
        return config;
    }

    private boolean record(ClientQuote quote) {
        sentToAll.add(ClientTier.of(quote.tierId) + ":" + quote.pairId);
        if (quote.tierId == watched.id) {
            long tick = PairRegistry.DEFAULT.tickUnits(quote.pairId);
            sent.add(quote.pairId + ":"
                    + (quote.bandCount > 0 ? quote.bids[0] / tick + "/" + quote.asks[0] / tick : "none"));
            reasons.add(reason(quote.sendReason));
        }
        return true;
    }

    /** By tier id. */
    private long[] sentCounts() {
        return Arrays.stream(counters.sent).mapToLong(AtomicCounter::get).toArray();
    }

    private static SendReason reason(int id) {
        for (SendReason reason : SendReason.values()) {
            if (reason.id == id) {
                return reason;
            }
        }
        throw new AssertionError("unknown reason: " + id);
    }

    /** Prices in ticks of a pair without the yen. */
    private static long[] band(long volume, long bid, long ask) {
        return Quotes.band(volume, bid * TICK, ask * TICK);
    }

    private static LadderQuote yenQuote(long bid, long ask) {
        return quote(YEN, 1, Quotes.band(1, bid * YEN_TICK, ask * YEN_TICK));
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
                new UnsafeBuffer(ByteBuffer.allocateDirect(32 * 1024)),
                new UnsafeBuffer(ByteBuffer.allocateDirect(8 * 1024)));
    }
}
