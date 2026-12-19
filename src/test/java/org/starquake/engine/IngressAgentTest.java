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
import org.starquake.codec.LadderQuote;
import org.starquake.codec.VendorQuoteCodec;
import org.starquake.feed.FeedCounters;
import org.starquake.feed.FeedHandlerAgent;
import org.starquake.feed.Ticks;
import org.starquake.feed.VendorMapper;
import org.starquake.refdata.LpRegistry;
import org.starquake.refdata.PairRegistry;
import org.starquake.sbe.InstrumentType;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.starquake.engine.Quotes.band;
import static org.starquake.engine.Quotes.quote;

@Timeout(20)
class IngressAgentTest {
    /** The test cleanser turns away quotes with this id. */
    private static final long DIRTY = -1;

    private final UnsafeBuffer buffer = new UnsafeBuffer(ByteBuffer.allocateDirect(1024));
    private final IngressCounters counters = new IngressCounters(countersManager());
    private final VendorQuoteCodec codec = new VendorQuoteCodec();
    private final LatestBookStore store = new LatestBookStore(1);
    private final ConflatingRing ring = new ConflatingRing(1);

    private MediaDriver driver;
    private Aeron aeron;
    private Publication feedA;
    private Publication feedB;
    private IngressAgent agent;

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
        agent = new IngressAgent(new ShardConfig(1, 1), LpRegistry.DEFAULT.maxLpId(),
                quote -> quote.quoteId != DIRTY, store, ring, counters, inA, inB);
        awaitConnected(feedA);
        awaitConnected(feedB);
    }

    @AfterEach
    void stop() {
        aeron.close();
        driver.close();
    }

    @Test
    void conflatesABurstForOnePairIntoOneEntryWithTheLatestPrices() {
        for (int i = 1; i <= 1000; i++) {
            send(feedA, quote(1, 1, band(1, i, i + 10)));
        }

        List<CompositeBook> books = drain();
        assertEquals(1, books.size());
        assertEquals(1000, books.getFirst().bids[0]);
        assertEquals(1000, counters.bookUpdates.get());
        assertEquals(1, counters.published.get());
        assertEquals(999, counters.conflated.get());
    }

    @Test
    void combinesLpsAcrossFeeds() {
        send(feedA, quote(1, 1, band(1, 100, 110)));
        send(feedB, quote(1, 2, band(1, 101, 112)));

        CompositeBook book = drain().getFirst();
        assertEquals(101, book.bids[0]);
        assertEquals(2, book.bidLpIds[0]);
        assertEquals(110, book.asks[0]);
        assertEquals(1, book.askLpIds[0]);
    }

    @Test
    void keepsOneLpOnTwoFeedsApart() {
        send(feedA, quote(1, 2, band(1, 101, 112)));
        send(feedB, quote(1, 2, band(1, 100, 110)));

        CompositeBook book = drain().getFirst();
        assertEquals(101, book.bids[0]);
        assertEquals(0, book.bidFeeds[0]);
        assertEquals(110, book.asks[0]);
        assertEquals(1, book.askFeeds[0]);
    }

    @Test
    void countsAndDropsQuotesUnfitForTheBook() {
        LadderQuote forward = quote(1, 1, band(1, 100, 110));
        forward.instrumentType = InstrumentType.FORWARD;
        LadderQuote dirty = quote(1, 1, band(1, 100, 110));
        dirty.quoteId = DIRTY;

        send(feedA, quote(1, 0, band(1, 100, 110)));
        send(feedA, quote(1, 4, band(1, 100, 110)));
        send(feedA, quote(1, 65_535, band(1, 100, 110)));
        send(feedA, forward);
        send(feedA, quote(1, 1, band(0, 100, 110)));
        send(feedA, quote(1, 1, band(1, 0, 110)));
        send(feedA, quote(1, 1, band(1, 100, 110), band(2, 100, -1)));
        send(feedA, dirty);

        assertEquals(3, counters.unknownLp.get());
        assertEquals(1, counters.notSpot.get());
        assertEquals(3, counters.badLevel.get());
        assertEquals(1, counters.dirty.get());
        assertEquals(0, counters.bookUpdates.get());
        assertEquals(0, drain().size());
    }

    @Test
    void countsAndDropsWhatItCannotUse() {
        send(feedA, quote(2, 1, band(1, 100, 110)));
        offer(feedA, 4);

        assertEquals(1, counters.notOwned.get());
        assertEquals(1, counters.malformed.get());
        assertEquals(2, counters.received.get());
        assertEquals(0, drain().size());
    }

    @Test
    void takesQuotesFromTheFeedHandler() {
        try (Subscription vendorIn = aeron.addSubscription("aeron:ipc", 3);
             Publication vendor = aeron.addPublication("aeron:ipc", 3)) {
            FeedHandlerAgent feedHandler = new FeedHandlerAgent(vendorIn, feedA,
                    new VendorMapper(PairRegistry.DEFAULT, LpRegistry.DEFAULT),
                    new FeedCounters(countersManager()));
            awaitConnected(vendor);

            int length = new Ticks().encode(buffer);
            while (vendor.offer(buffer, 0, length) < 0) {
                Thread.onSpinWait();
            }
            while (feedHandler.doWork() == 0) {
                Thread.onSpinWait();
            }
            awaitWork();

            CompositeBook book = drain().getFirst();
            assertEquals(1, book.pairId);
            assertEquals(2, book.levelCount);
            assertEquals(108_498_000, book.bids[0]);
            assertEquals(2, book.bidLpIds[0]);
        }
    }

    private List<CompositeBook> drain() {
        List<CompositeBook> books = new ArrayList<>();
        ring.drain(slot -> {
            CompositeBook book = new CompositeBook();
            store.read(slot, book);
            books.add(book);
        }, 10);
        return books;
    }

    private void send(Publication feed, LadderQuote quote) {
        offer(feed, codec.encode(quote, buffer, 0));
    }

    /** Offers the first {@code length} bytes of the buffer and lets the agent consume them. */
    private void offer(Publication feed, int length) {
        while (feed.offer(buffer, 0, length) < 0) {
            Thread.onSpinWait();
        }
        awaitWork();
    }

    private void awaitWork() {
        while (agent.doWork() == 0) {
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
