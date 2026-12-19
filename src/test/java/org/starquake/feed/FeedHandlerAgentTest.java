package org.starquake.feed;

import io.aeron.Aeron;
import io.aeron.CommonContext;
import io.aeron.Publication;
import io.aeron.Subscription;
import io.aeron.driver.MediaDriver;
import io.aeron.driver.ThreadingMode;
import org.agrona.DirectBuffer;
import org.agrona.concurrent.UnsafeBuffer;
import org.agrona.concurrent.status.CountersManager;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.starquake.codec.DecodeResult;
import org.starquake.codec.LadderQuote;
import org.starquake.codec.VendorQuoteCodec;
import org.starquake.refdata.LpRegistry;
import org.starquake.refdata.PairRegistry;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

@Timeout(10)
class FeedHandlerAgentTest {
    private final UnsafeBuffer buffer = new UnsafeBuffer(ByteBuffer.allocateDirect(1024));
    private final FeedCounters counters = new FeedCounters(new CountersManager(
            new UnsafeBuffer(ByteBuffer.allocateDirect(16 * 1024)),
            new UnsafeBuffer(ByteBuffer.allocateDirect(4 * 1024))));

    private MediaDriver driver;
    private Aeron aeron;
    private Subscription in;
    private Publication vendor;
    private Publication internal;
    private FeedHandlerAgent agent;

    @BeforeEach
    void start() {
        driver = MediaDriver.launch(new MediaDriver.Context()
                .aeronDirectoryName(CommonContext.generateRandomDirName())
                .threadingMode(ThreadingMode.SHARED)
                .dirDeleteOnShutdown(true));
        aeron = Aeron.connect(new Aeron.Context().aeronDirectoryName(driver.aeronDirectoryName()));
        in = aeron.addSubscription("aeron:ipc", 1);
        vendor = aeron.addPublication("aeron:ipc", 1);
        internal = aeron.addPublication("aeron:ipc", 2);
        agent = new FeedHandlerAgent(in, internal, PairRegistry.DEFAULT, LpRegistry.DEFAULT, counters);
        while (!vendor.isConnected() || !in.isConnected()) {
            Thread.onSpinWait();
        }
    }

    @AfterEach
    void stop() {
        aeron.close();
        driver.close();
    }

    @Test
    void publishesAGoodTickInOurFormat() {
        try (Subscription out = aeron.addSubscription("aeron:ipc", 2)) {
            awaitConnected(out);
            send(new Ticks());

            List<LadderQuote> received = receive(out, 1);

            assertEquals(1, received.getFirst().pairId);
            assertEquals(108_498_000, received.getFirst().bids[0]);
            assertEquals(1, counters.published.get());
            assertEquals(1, counters.received.get());
        }
    }

    @Test
    void countsAndDropsATickFromAnUnknownSource() {
        Ticks symbol = new Ticks();
        symbol.symbol = "XXXXXX";
        Ticks lp = new Ticks();
        lp.lp = "NOPE";
        lp.sequence = 6;

        send(symbol);
        send(lp);

        assertEquals(1, counters.unknownSymbol.get());
        assertEquals(1, counters.unknownLp.get());
        assertEquals(0, counters.ticksMissed.get(), "a rejected tick still arrived");
        assertEquals(0, counters.published.get() + counters.withdrawalsPublished.get() + counters.notConnected.get());
    }

    @Test
    void publishesAWithdrawalForEachTickItCannotUse() {
        Ticks range = new Ticks();
        range.exponent = -9;
        Ticks bands = new Ticks();
        bands.bands = 11;
        Ticks size = new Ticks();
        size.sizeStep = 0;
        Ticks price = new Ticks();
        price.bid = 0;
        Ticks crossed = new Ticks();
        crossed.bid = crossed.ask + 1;

        try (Subscription out = aeron.addSubscription("aeron:ipc", 2)) {
            awaitConnected(out);
            List<Ticks> bad = List.of(range, bands, size, price, crossed);
            send(new Ticks());
            for (int i = 0; i < bad.size(); i++) {
                bad.get(i).sequence = 6 + i;
                send(bad.get(i));
            }

            List<LadderQuote> received = receive(out, 6);
            assertEquals(2, received.getFirst().levelCount);
            for (int i = 1; i < received.size(); i++) {
                assertEquals(0, received.get(i).levelCount);
                assertEquals(1, received.get(i).pairId);
                assertEquals(2, received.get(i).lpId);
                assertEquals(5 + i, received.get(i).quoteId);
            }
        }
        assertEquals(1, counters.priceOutOfRange.get());
        assertEquals(1, counters.tooManyBands.get());
        assertEquals(1, counters.badSize.get());
        assertEquals(1, counters.badPrice.get());
        assertEquals(1, counters.crossed.get());
        assertEquals(1, counters.published.get());
        assertEquals(5, counters.withdrawalsPublished.get());
        assertEquals(0, counters.ticksMissed.get());
    }

    @Test
    void letsAJumpThrough() {
        Ticks jumped = new Ticks();
        jumped.sequence = 6;
        jumped.bid *= 2;
        jumped.ask *= 2;

        try (Subscription out = aeron.addSubscription("aeron:ipc", 2)) {
            awaitConnected(out);
            send(new Ticks());
            send(jumped);

            assertEquals(216_996_000, receive(out, 2).getLast().bids[0]);
        }
        assertEquals(2, counters.published.get());
    }

    @Test
    void countsMalformedMessagesWithoutThrowing() {
        int length = new Ticks().encode(buffer);

        offer(length - 1);
        offer(4);
        buffer.putShort(4, (short) 1); // schema id
        offer(length);

        assertEquals(3, counters.malformed.get());
        assertEquals(3, counters.received.get());
    }

    @Test
    void countsMissedTicksAndSequenceResets() {
        Ticks ticks = new Ticks();
        send(ticks);
        ticks.sequence = 9;
        send(ticks);
        assertEquals(3, counters.ticksMissed.get());

        ticks.sequence = 0;
        send(ticks);
        ticks.sequence = 1;
        send(ticks);
        assertEquals(1, counters.sequenceResets.get());
        assertEquals(3, counters.ticksMissed.get());
    }

    @Test
    void sendsTheLatestOfEachSourceOnceSomethingListens() {
        Ticks first = new Ticks();
        Ticks latest = new Ticks();
        latest.sequence = 6;
        latest.bid++;
        Ticks otherLp = new Ticks();
        otherLp.sequence = 7;
        otherLp.lp = "LPAA";
        Ticks pulled = new Ticks();
        pulled.sequence = 8;
        pulled.lp = "LPCC";
        pulled.bid = 0;
        send(first);
        send(latest);
        send(otherLp);
        send(pulled);
        assertEquals(4, counters.notConnected.get());
        assertEquals(0, agent.doWork());

        try (Subscription out = aeron.addSubscription("aeron:ipc", 2)) {
            awaitConnected(out);
            agent.doWork();

            List<Long> ids = receive(out, 3).stream().map(quote -> quote.quoteId).sorted().toList();
            assertEquals(List.of(6L, 7L, 8L), ids);
            assertEquals(2, counters.published.get());
            assertEquals(1, counters.withdrawalsPublished.get());
            assertEquals(0, agent.doWork());
        }
    }

    @Test
    void recoversFromBackPressureWithTheLatestPrice() {
        try (Subscription out = aeron.addSubscription("aeron:ipc?term-length=64k", 3);
             Publication small = aeron.addPublication("aeron:ipc?term-length=64k", 3)) {
            agent = new FeedHandlerAgent(in, small, PairRegistry.DEFAULT, LpRegistry.DEFAULT, counters);
            while (!out.isConnected() || !small.isConnected()) {
                Thread.onSpinWait();
            }
            Ticks ticks = new Ticks();
            while (counters.backPressured.get() < 5) {
                ticks.sequence++;
                send(ticks);
            }

            List<Long> ids = new ArrayList<>();
            while (ids.isEmpty() || ids.getLast() != ticks.sequence) {
                out.poll((b, offset, length, header) -> ids.add(decode(b, offset, length).quoteId), 10);
                agent.doWork();
            }

            // The last five could not be sent. Only the newest of them was kept.
            assertEquals(ticks.sequence - 5, ids.get(ids.size() - 2));
        }
    }

    private List<LadderQuote> receive(Subscription out, int count) {
        List<LadderQuote> received = new ArrayList<>();
        while (received.size() < count) {
            out.poll((b, offset, length, header) -> received.add(decode(b, offset, length)), 10);
        }
        return received;
    }

    private static LadderQuote decode(DirectBuffer buffer, int offset, int length) {
        LadderQuote quote = new LadderQuote();
        assertEquals(DecodeResult.OK, new VendorQuoteCodec().decode(buffer, offset, length, quote));
        return quote;
    }

    private void awaitConnected(Subscription subscription) {
        while (!subscription.isConnected() || !internal.isConnected()) {
            Thread.onSpinWait();
        }
    }

    private void send(Ticks ticks) {
        offer(ticks.encode(buffer));
    }

    /** Offers the first {@code length} bytes of the buffer and lets the agent consume them. */
    private void offer(int length) {
        while (vendor.offer(buffer, 0, length) < 0) {
            Thread.onSpinWait();
        }
        while (agent.doWork() == 0) {
            Thread.onSpinWait();
        }
    }
}
