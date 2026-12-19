package org.starquake.feed;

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
        Subscription in = aeron.addSubscription("aeron:ipc", 1);
        vendor = aeron.addPublication("aeron:ipc", 1);
        internal = aeron.addPublication("aeron:ipc", 2);
        agent = new FeedHandlerAgent(in, internal, new VendorMapper(PairRegistry.DEFAULT, LpRegistry.DEFAULT), counters);
        while (!vendor.isConnected()) {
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

            VendorQuoteCodec codec = new VendorQuoteCodec();
            List<LadderQuote> received = new ArrayList<>();
            while (received.isEmpty()) {
                out.poll((b, offset, length, header) -> {
                    LadderQuote quote = new LadderQuote();
                    assertEquals(DecodeResult.OK, codec.decode(b, offset, length, quote));
                    received.add(quote);
                }, 10);
            }

            assertEquals(1, received.getFirst().pairId);
            assertEquals(108_498_000, received.getFirst().bids[0]);
            assertEquals(1, counters.published.get());
            assertEquals(1, counters.received.get());
        }
    }

    @Test
    void countsEachKindOfRejectAndPublishesNothing() {
        Ticks symbol = new Ticks();
        symbol.symbol = "XXXXXX";
        Ticks lp = new Ticks();
        lp.lp = "NOPE";
        lp.sequence = 6;
        Ticks price = new Ticks();
        price.bid = 0;
        price.sequence = 7;
        Ticks bands = new Ticks();
        bands.bands = 11;
        bands.sequence = 8;

        send(symbol);
        send(lp);
        send(price);
        send(bands);

        assertEquals(1, counters.unknownSymbol.get());
        assertEquals(1, counters.unknownLp.get());
        assertEquals(1, counters.badPrice.get());
        assertEquals(1, counters.tooManyBands.get());
        assertEquals(0, counters.ticksMissed.get(), "a rejected tick still arrived");
        assertEquals(0, counters.published.get() + counters.notConnected.get());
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
    void dropsAndCountsWhenNothingIsListening() {
        send(new Ticks());

        assertEquals(1, counters.notConnected.get());
        assertEquals(0, counters.published.get());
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
