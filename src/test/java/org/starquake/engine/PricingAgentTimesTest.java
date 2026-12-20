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
import org.starquake.config.TierConfig;
import org.starquake.observe.EngineObserver;
import org.starquake.refdata.ClientTier;
import org.starquake.refdata.PairRegistry;

import java.lang.management.ManagementFactory;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.starquake.engine.Quotes.quote;
import static org.starquake.observe.EngineObserver.NOT_HELD;
import static org.starquake.refdata.ClientTier.GOLD;
import static org.starquake.refdata.ClientTier.PLATINUM;

/**
 * What the observer is told. The clock moves on by one at every read, so each time below also says how often the clock
 * was read before it: twice per quote stored, once to see whether a release is due, twice per book and twice per price.
 */
@Timeout(20)
class PricingAgentTimesTest {
    private static final long[] BANDS = {1, 5};
    private static final long TICK = 1_000;
    /** Each test starts here, well after the first prices were sent. */
    private static final long START = 1_000_000;

    private final UnsafeBuffer buffer = new UnsafeBuffer(ByteBuffer.allocateDirect(1024));
    private final VendorQuoteCodec codec = new VendorQuoteCodec();
    private final PricingCounters counters = new PricingCounters(new CountersManager(
            new UnsafeBuffer(ByteBuffer.allocateDirect(32 * 1024)),
            new UnsafeBuffer(ByteBuffer.allocateDirect(8 * 1024))));

    private final List<List<Long>> stored = new ArrayList<>();
    private final List<List<Long>> prices = new ArrayList<>();
    /** For each book, since when it was due and when its turn came. */
    private final List<List<Long>> books = new ArrayList<>();
    private final List<Long> newestOnTheWire = new ArrayList<>();
    /** Of each quote sent for pair 1, the vendor's time of its newest tick and how long that was kept back. */
    private final List<List<Long>> sourceAndHeld = new ArrayList<>();
    private final FakeConfigs configs = new FakeConfigs();
    private QuotePublisher publisher = this::accept;
    private long publishedAt;
    private long pair1PublishedAt;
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
        agent = agent(Collections.nCopies(ClientTier.COUNT, quote -> publisher.publish(quote)), new EngineObserver() {
            @Override
            public void onQuoteStored(long feedSent, long read, long storedAt) {
                stored.add(List.of(feedSent, read, storedAt));
            }

            @Override
            public void onBookBuilt(long dueSince, long taken, long aggregated) {
                books.add(List.of(dueSince, taken, aggregated));
            }

            @Override
            public void onPriceSent(long newestReceived, long oldestReceived, long heldSince, long started,
                                    long priced, long sent) {
                prices.add(List.of(newestReceived, oldestReceived, heldSince, started, priced, sent));
            }
        });
        configs.change(1, PLATINUM, config -> { });
        configs.change(2, PLATINUM, config -> { });
        settle();
        // No quote caused those.
        assertEquals(List.of(), books);
        assertEquals(List.of(), prices);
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

        assertEquals(List.of(List.of(1_007L, at(1), at(2))), stored);
        assertEquals(List.of(List.of(at(2), at(4), at(5))), books);
        assertEquals(List.of(List.of(1_000L, 1_000L, NOT_HELD, at(5), at(6), at(7))), prices);
        assertEquals(List.of(1_000L), newestOnTheWire);
        assertEquals(List.of(List.of(995L, 0L)), sourceAndHeld);
    }

    @Test
    void conflatedQuotesGiveTheNewestAndTheOldestWhateverOrderTheyCameIn() {
        // The third was resent by the feed handler, so it comes behind a newer one.
        send(received(1_010, quote(1, 1, band(1, 100, 110))));
        send(received(1_030, quote(1, 2, band(1, 100, 110))));
        send(received(1_005, quote(1, 3, band(1, 100, 110))));
        agent.doWork();

        assertEquals(3, stored.size());
        assertEquals(List.of(List.of(at(2), at(8), at(9))), books);
        assertEquals(List.of(List.of(1_030L, 1_005L, NOT_HELD, at(9), at(10), at(11))), prices);
        assertEquals(List.of(1_030L), newestOnTheWire);
        assertEquals(List.of(List.of(1_025L, 0L)), sourceAndHeld, "the vendor's time of the same tick");
    }

    @Test
    void theTimesStartAgainAfterAPriceIsSent() {
        send(received(1_000, quote(1, 1, band(1, 100, 110))));
        agent.doWork();
        send(received(2_000, quote(1, 1, band(1, 101, 111))));
        agent.doWork();

        assertEquals(List.of(at(9), at(11), at(12)), books.getLast());
        assertEquals(List.of(2_000L, 2_000L, NOT_HELD, at(12), at(13), at(14)), prices.getLast());
    }

    @Test
    void aRefusedAttemptIsNotReportedAndItsWaitCarriesOver() {
        publisher = quote -> false;
        send(received(1_000, quote(1, 1, band(1, 100, 110))));
        agent.doWork();
        now += TierThrottle.RETRY_NANOS;
        agent.doWork();
        assertEquals(2, counters.booksRefused.get());
        assertEquals(List.of(), books);
        assertEquals(List.of(), prices);

        publisher = this::accept;
        send(received(2_000, quote(1, 1, band(1, 101, 111))));
        now += TierThrottle.RETRY_NANOS;
        agent.doWork();

        assertEquals(1, books.size());
        assertEquals(at(2), books.getFirst().getFirst());
        assertEquals(List.of(2_000L, 1_000L, NOT_HELD), prices.getFirst().subList(0, 3));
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

        assertEquals(at(2), books.getFirst().getFirst());
        assertEquals(List.of(2_000L, 1_000L), prices.getFirst().subList(0, 2));
    }

    @Test
    void aPairGoingEmptyIsTimedLikeAnyOtherChange() {
        send(received(1_000, quote(1, 1, band(1, 100, 110))));
        agent.doWork();
        long empty = counters.emptyQuotes.get();
        send(received(2_000, quote(1, 1)));
        agent.doWork();

        assertEquals(List.of(2_007L, at(8), at(9)), stored.getLast());
        assertEquals(List.of(2_000L, 2_000L, NOT_HELD, at(12), at(13), at(14)), prices.getLast());
        assertEquals(empty + 1, counters.emptyQuotes.get());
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

        assertEquals(List.of(at(2), at(4)), books.stream().map(List::getFirst).toList());
        assertEquals(List.of(1_000L, 1_000L), prices.get(0).subList(0, 2));
        assertEquals(List.of(2_000L, 2_000L), prices.get(1).subList(0, 2));
    }

    @Test
    void aHeldPriceSaysSinceWhenAndItsBookWasDueWhenTheIntervalEnded() {
        configs.change(1, PLATINUM, config -> config.intervalMicros = 5_000);
        settle();
        // It was decided one read of the clock before it was published.
        long intervalEnds = publishedAt - 1 + 5_000_000;

        // A price at the end of the interval, then two changes that must wait for the next one.
        now = intervalEnds;
        send(received(1_000, quote(1, 1, band(1, 100, 110))));
        agent.doWork();
        assertEquals(List.of(1_000L, 1_000L, NOT_HELD), prices.getLast().subList(0, 3));
        send(received(2_000, quote(1, 1, band(1, 101, 111))));
        agent.doWork();
        long heldSince = books.getLast().getLast();
        send(received(3_000, quote(1, 1, band(1, 102, 112))));
        agent.doWork();
        assertEquals(1, prices.size());
        assertEquals(3, books.size(), "a book is reported even if every tier holds");

        now = intervalEnds + 5_000_000 + 40;
        agent.doWork();

        assertEquals(List.of(3_000L, 2_000L, heldSince), prices.getLast().subList(0, 3));
        assertEquals(List.of(intervalEnds + 5_000_000, now - 3), books.getLast().subList(0, 2));
    }

    /** Only what the throttle chose: not for an older tick, and not the 40 ns that we are late. */
    @Test
    void aQuoteSaysHowLongItsNewestTickWasKeptBack() {
        configs.change(1, PLATINUM, config -> config.intervalMicros = 5_000);
        settle();
        long intervalEnds = publishedAt - 1 + 5_000_000;
        now = intervalEnds;
        send(received(1_000, quote(1, 1, band(1, 100, 110))));
        agent.doWork();
        assertEquals(List.of(995L, 0L), sourceAndHeld.getLast());

        send(received(2_000, quote(1, 1, band(1, 101, 111))));
        agent.doWork();
        now += 1_000_000;
        send(received(3_000, quote(1, 1, band(1, 102, 112))));
        agent.doWork();
        long newestKeptSince = books.getLast().getLast();
        // Resent by the feed handler. It is older, so the wait goes on.
        send(received(2_500, quote(1, 2, band(1, 101, 112))));
        agent.doWork();

        now = intervalEnds + 5_000_000 + 40;
        agent.doWork();
        assertEquals(List.of(2_995L, intervalEnds + 5_000_000 - newestKeptSince), sourceAndHeld.getLast());
    }

    @Test
    void aRepeatedQuoteAddsTheTimeSinceItWasFirstSent() {
        settle();
        send(received(1_000, quote(1, 1, band(1, 100, 110))));
        agent.doWork();
        assertEquals(List.of(995L, 0L), sourceAndHeld.getLast());

        for (int repeat = 1; repeat <= 2; repeat++) {
            // It is late by 500 the first time, which is not the throttle's doing, and neither is it lost from the next.
            long sentBefore = pair1PublishedAt - 1;
            long kept = sourceAndHeld.getLast().getLast();
            now = sentBefore + TierThrottle.REFRESH_NANOS + (repeat == 1 ? 500 : 0);
            // The other pair is due as well.
            agent.doWork();
            agent.doWork();
            assertEquals(List.of(995L, kept + TierThrottle.REFRESH_NANOS), sourceAndHeld.getLast());
        }

        send(received(9_000, quote(1, 1, band(1, 101, 111))));
        agent.doWork();
        assertEquals(List.of(8_995L, 0L), sourceAndHeld.getLast(), "a new tick starts again");
    }

    @Test
    void waitingAfterARefusalIsNotTheThrottlesDoing() {
        configs.change(1, PLATINUM, config -> config.intervalMicros = 5_000);
        settle();
        long intervalEnds = publishedAt - 1 + 5_000_000;
        now = intervalEnds - 1_000_000;
        send(received(1_000, quote(1, 1, band(1, 100, 110))));
        agent.doWork();
        long keptSince = books.getLast().getLast();

        publisher = quote -> false;
        now = intervalEnds;
        agent.doWork();
        publisher = this::accept;
        now += 3 * TierThrottle.RETRY_NANOS;
        agent.doWork();

        assertEquals(List.of(995L, intervalEnds - keptSince), sourceAndHeld.getLast());
    }

    /** The floor was over long before anything brought us back to the pair. */
    @Test
    void aBreakoutThatGoesLongAfterTheFloorWasKeptBackOnlyUntilThen() {
        openForABreakout(100_000);
        // It was sent the new settings at the time of the first of these, and now is 3 ms later.
        long sentAt = pair1PublishedAt - 1;
        now = sentAt + 500_000;
        send(received(1_000, quote(1, 1, band(1, 100_100, 100_110))));
        agent.doWork();
        long keptSince = books.getLast().getLast();
        assertEquals(List.of(), prices, "too soon");

        now = sentAt + 30_000_000;
        // Brings us back to the pair, and is older than the tick that moved it.
        send(received(900, quote(1, 2, band(1, 100_099, 100_111))));
        agent.doWork();

        assertEquals(1, counters.breakouts[PLATINUM.id].get());
        assertEquals(List.of(995L, sentAt + 2_000_000 - keptSince), sourceAndHeld.getLast());
    }

    @Test
    void aTickThatCameWhileTheTierWasOffWasKeptBackUntilItWasOnAgain() {
        configs.change(1, PLATINUM, config -> config.enabled = false);
        settle();
        send(received(1_000, quote(1, 1, band(1, 100, 110))));
        agent.doWork();
        long keptSince = books.getLast().getLast();
        assertEquals(List.of(), sourceAndHeld);

        now += 600_000_000;
        configs.change(1, PLATINUM, config -> config.enabled = true);
        agent.doWork();

        assertEquals(List.of(995L, pair1PublishedAt - 1 - keptSince), sourceAndHeld.getLast());
    }

    @Test
    void soWasATickThatCameBeforeTheTierHadAnySettings() {
        send(received(1_000, quote(1, 1, band(1, 100, 110))));
        agent.doWork();
        long seenAt = books.getLast().getLast();
        assertEquals(List.of(List.of(995L, 0L)), sourceAndHeld, "only Platinum has settings, and it is open");

        now += 600_000_000;
        configs.change(1, GOLD, config -> { });
        agent.doWork();

        assertEquals(2, sourceAndHeld.size());
        assertEquals(List.of(995L, pair1PublishedAt - 1 - seenAt), sourceAndHeld.getLast());
    }

    /** A look in the millisecond after a refusal sends nothing either, but that is our doing and no rule's. */
    @Test
    void aTickThatCameWhileARefusedChangeWaitedToBeTriedAgainWasNotKeptBack() {
        configs.change(1, PLATINUM, config -> config.intervalMicros = 500_000);
        settle();
        now += 1_000_000;
        publisher = quote -> false;
        configs.change(1, PLATINUM, config -> config.skewTicks = 1);
        agent.doWork();
        publisher = this::accept;

        now += TierThrottle.RETRY_NANOS / 2;
        send(received(1_000, quote(1, 1, band(1, 100, 110))));
        agent.doWork();
        assertEquals(List.of(), sourceAndHeld, "too soon after the refusal");
        now += TierThrottle.RETRY_NANOS;
        agent.doWork();

        assertEquals(List.of(List.of(995L, 0L)), sourceAndHeld);
    }

    /** Unlike an interval, the desk's change is free to go whenever we get to it. So the refusal itself must end the wait. */
    @Test
    void norIsWaitingAfterARefusedChangeByTheDesk() {
        configs.change(1, PLATINUM, config -> config.intervalMicros = 500_000);
        settle();
        send(received(1_000, quote(1, 1, band(1, 100, 110))));
        agent.doWork();
        long keptSince = books.getLast().getLast();
        now += 1_000_000;
        long[] refusedAt = new long[1];
        publisher = quote -> {
            refusedAt[0] = now - 1;
            return false;
        };
        configs.change(1, PLATINUM, config -> config.skewTicks = 1);
        agent.doWork();

        publisher = this::accept;
        now += 3 * TierThrottle.RETRY_NANOS;
        agent.doWork();

        assertEquals(List.of(995L, refusedAt[0] - keptSince), sourceAndHeld.getLast());
    }

    @Test
    void aBreakoutInTheTurnThatSeesTheMoveWasNotHeldWhateverWasHeldBefore() {
        openForABreakout();
        send(received(1_000, quote(1, 1, band(1, 100_000, 100_010))));
        agent.doWork();
        assertEquals(List.of(), prices, "too small a move");

        send(received(2_000, quote(1, 1, band(1, 100_100, 100_110))));
        agent.doWork();

        assertEquals(1, counters.breakouts[PLATINUM.id].get());
        assertEquals(List.of(2_000L, 1_000L, NOT_HELD), prices.getLast().subList(0, 3));
    }

    @Test
    void aBreakoutThatHadToWaitForTheFloorWasHeld() {
        openForABreakout();
        now -= 2_000_000;
        send(received(1_000, quote(1, 1, band(1, 100_100, 100_110))));
        agent.doWork();
        assertEquals(List.of(), prices, "too soon");
        long heldSince = books.getLast().getLast();

        now += 2_000_000;
        send(received(2_000, quote(1, 1, band(1, 100_101, 100_111))));
        agent.doWork();

        assertEquals(1, counters.breakouts[PLATINUM.id].get());
        assertEquals(List.of(2_000L, 1_000L, heldSince), prices.getLast().subList(0, 3));
    }

    @Test
    void aRefusedBreakoutWasHeldSinceTheFirstAttempt() {
        long refusedAt = refuseABreakout();
        now += TierThrottle.RETRY_NANOS;
        agent.doWork();

        assertEquals(1, counters.breakouts[PLATINUM.id].get());
        assertEquals(List.of(2_000L, 1_000L, refusedAt), prices.getLast().subList(0, 3));
    }

    @Test
    void aRefusedBreakoutWasHeldSinceTheFirstAttemptEvenIfAnotherQuoteCameBeforeTheRetry() {
        long refusedAt = refuseABreakout();
        now += TierThrottle.RETRY_NANOS;
        send(received(1_002_000, quote(1, 1, band(1, 100_100, 100_110))));
        agent.doWork();

        assertEquals(1, counters.breakouts[PLATINUM.id].get());
        assertEquals(List.of(1_002_000L, 1_000L, refusedAt), prices.getLast().subList(0, 3));
    }

    /** A small change is held, then a breakout is refused. The next attempt will succeed. */
    private long refuseABreakout() {
        openForABreakout();
        send(received(1_000, quote(1, 1, band(1, 100_000, 100_010))));
        agent.doWork();
        publisher = quote -> {
            publishedAt = now;
            return false;
        };
        send(received(2_000, quote(1, 1, band(1, 100_100, 100_110))));
        agent.doWork();
        assertEquals(1, counters.booksRefused.get());
        assertEquals(List.of(), prices);
        publisher = this::accept;
        // It was decided one read of the clock before it was published.
        return publishedAt - 1;
    }

    /** The turn that saw the move threw. Nothing new was read in the one that sends it, so it did not go at once. */
    @Test
    void aBreakoutWithNoNewQuoteWasHeld() {
        openForABreakout(10_000_000);
        send(received(1_000, quote(1, 1, band(1, 100_000, 100_010))));
        agent.doWork();
        long heldSince = books.getLast().getLast();
        publisher = quote -> {
            throw new IllegalStateException("bug");
        };
        send(received(2_000, quote(1, 1, band(1, 100_100, 100_110))));
        assertThrows(IllegalStateException.class, agent::doWork);

        publisher = this::accept;
        now += TierThrottle.REFRESH_NANOS;
        // Other pairs are due for a refresh too.
        while (prices.isEmpty()) {
            agent.doWork();
        }

        assertEquals(1, counters.breakouts[PLATINUM.id].get());
        assertEquals(List.of(2_000L, 1_000L, heldSince), prices.getLast().subList(0, 3));
    }

    /** Ends 3 ms after a price, with an interval of 100 ms, a breakout at 5 basis points and a floor of 2 ms. */
    private void openForABreakout() {
        openForABreakout(100_000);
    }

    private void openForABreakout(int intervalMicros) {
        send(received(500, quote(1, 1, band(1, 100_000, 100_010))));
        agent.doWork();
        configs.change(1, PLATINUM, config -> {
            config.intervalMicros = intervalMicros;
            config.breakoutMilliBps = 5_000;
            config.breakoutFloorMicros = 2_000;
        });
        settle();
        prices.clear();
        now += 3_000_000;
    }

    @Test
    void oneBookForAllTiersAndEachTierHasItsOwnTimes() {
        configs.change(1, GOLD, config -> config.intervalMicros = 5_000);
        settle();
        send(received(1_000, quote(1, 1, band(1, 100, 110))));
        agent.doWork();
        assertEquals(1, books.size());
        assertEquals(1, prices.size());
        long heldSince = books.getFirst().getLast();

        now += 5_000_000;
        send(received(2_000, quote(1, 1, band(1, 101, 111))));
        agent.doWork();

        assertEquals(2, books.size());
        long aggregated = books.getLast().getLast();
        assertEquals(List.of(List.of(2_000L, 2_000L, NOT_HELD, aggregated, aggregated + 1, aggregated + 2),
                List.of(2_000L, 1_000L, heldSince, aggregated + 2, aggregated + 3, aggregated + 4)),
                prices.subList(1, 3));
    }

    @Test
    void aBookIsReportedOnceEvenIfOneTierIsRefusedAndThatTierKeepsItsTimes() {
        configs.change(1, GOLD, config -> { });
        settle();
        publisher = quote -> quote.tierId == PLATINUM.id;
        send(received(1_000, quote(1, 1, band(1, 100, 110))));
        agent.doWork();
        assertEquals(1, books.size());
        assertEquals(1, prices.size());
        long retryAt = books.getFirst().getLast() + TierThrottle.RETRY_NANOS;

        publisher = this::accept;
        now = retryAt + 10;
        agent.doWork();

        assertEquals(List.of(1_000L, 1_000L, NOT_HELD), prices.getLast().subList(0, 3));
        assertEquals(2, prices.size());
        // The second book was not late for the quote but for the retry.
        assertEquals(retryAt, books.getLast().getFirst());
        assertEquals(2, books.size());
    }

    @Test
    void pricesNoQuoteCausedAreNotReportedButEndTheWaitOfTheQuotesInThem() {
        configs.change(1, PLATINUM, config -> config.intervalMicros = 5_000);
        settle();
        send(received(1_000, quote(1, 1, band(1, 100, 110))));
        agent.doWork();
        configs.change(1, PLATINUM, config -> config.skewTicks = 1);
        settle();
        assertEquals(1, books.size());
        // A refresh.
        now += TierThrottle.REFRESH_NANOS;
        newestOnTheWire.clear();
        sourceAndHeld.clear();
        agent.doWork();
        agent.doWork();
        assertEquals(1, books.size());
        assertEquals(List.of(), prices);
        assertTrue(newestOnTheWire.contains(1_000L), "the newest quote we have, however old");

        now += 5_000_000;
        send(received(9_000, quote(1, 1, band(1, 101, 111))));
        agent.doWork();
        assertEquals(List.of(9_000L, 9_000L, NOT_HELD), prices.getLast().subList(0, 3));
    }

    /** From the quote in the log to the client quotes in five logs, observed, with nothing left out. */
    @Test
    void allocatesNothingOnceWarmWithAllTiers() {
        List<Subscription> clients = new ArrayList<>();
        List<QuotePublisher> publishers = new ArrayList<>();
        for (ClientTier tier : ClientTier.values()) {
            Subscription client = aeron.addSubscription("aeron:ipc", tier.streamId);
            Publication out = aeron.addPublication("aeron:ipc", tier.streamId);
            awaitConnected(out, client);
            clients.add(client);
            publishers.add(new AeronQuotePublisher(out, () -> ++now, counters));
        }
        CountingObserver observer = new CountingObserver();
        PricingAgent observed = agent(publishers, observer);
        TierConfig[] all = new TierConfig[ClientTier.COUNT];
        for (ClientTier tier : ClientTier.values()) {
            all[tier.id] = configs.change(1, tier, config -> {
                config.intervalMicros = 50 * tier.id;
                config.breakoutMilliBps = 100;
                config.breakoutFloorMicros = 10 * tier.id;
            });
        }
        ThreadMXBean threads = (ThreadMXBean) ManagementFactory.getThreadMXBean();
        int rounds = 25_000;

        priceMany(observed, clients, all, rounds);
        long before = threads.getCurrentThreadAllocatedBytes();
        priceMany(observed, clients, all, rounds);
        long allocated = threads.getCurrentThreadAllocatedBytes() - before;

        assertTrue(allocated < rounds, "allocated " + allocated + " bytes");
        assertEquals(2 * (2 * rounds + rounds / 10), observer.stored);
        for (ClientTier tier : ClientTier.values()) {
            assertTrue(counters.sent[tier.id].get() > rounds / 10, tier.label);
        }
        // So every way through was taken.
        assertTrue(counters.held[GOLD.id].get() > rounds / 10);
        assertTrue(counters.breakouts[GOLD.id].get() > rounds / 10);
    }

    private final LadderQuote steady = quote(1, 1, band(1, 1_000, 1_010), band(5, 999, 1_011));
    private final LadderQuote moved = quote(1, 1, band(1, 1_100, 1_110), band(5, 1_099, 1_111));
    private final LadderQuote withdrawal = quote(1, 1);

    private void priceMany(PricingAgent observed, List<Subscription> clients, TierConfig[] all, int rounds) {
        for (int i = 0; i < rounds; i++) {
            send(steady);
            observed.doWork();
            now += 40_000;
            send(moved);
            observed.doWork();
            if (i % 10 == 0) {
                send(withdrawal);
                observed.doWork();
            }
            now += 10_000;
            observed.doWork();
            if (i % 100 == 0) {
                configs.repeat(all[i / 100 % all.length]);
            }
            for (int client = 0; client < clients.size(); client++) {
                while (clients.get(client).poll((buffer, offset, length, header) -> { }, 10) > 0) {
                    Thread.onSpinWait();
                }
            }
        }
    }

    private PricingAgent agent(List<QuotePublisher> to, EngineObserver observer) {
        return new PricingAgent(new ShardConfig(1, 1, 2), PairRegistry.DEFAULT, 3, BANDS,
                new PricingSteps(new BestPriceAggregator(BANDS.length), configs, to),
                () -> ++now, observer, counters, in);
    }

    /** Sends what the configuration asks for, then starts the clock of the test. */
    private void settle() {
        agent.doWork();
        agent.doWork();
        newestOnTheWire.clear();
        sourceAndHeld.clear();
        now = Math.max(now, START);
    }

    /** The time once the clock has been read this often since the start of the test. */
    private static long at(int reads) {
        return START + reads;
    }

    /** Prices in ticks. */
    private static long[] band(long volume, long bid, long ask) {
        return Quotes.band(volume, bid * TICK, ask * TICK);
    }

    private boolean accept(ClientQuote quote) {
        publishedAt = now;
        newestOnTheWire.add(quote.newestReceiveTimeNanos);
        if (quote.pairId == 1) {
            sourceAndHeld.add(List.of(quote.newestSourceTimeNanos, quote.heldNanos));
            pair1PublishedAt = now;
        }
        return true;
    }

    /** The feed handler always sends 7 after it receives. */
    private static LadderQuote received(long time, LadderQuote quote) {
        quote.receiveTimeNanos = time;
        quote.sendTimeNanos = time + 7;
        quote.sourceTimeNanos = time - 5;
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
