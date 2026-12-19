package org.starquake.feed;

import io.aeron.Aeron;
import io.aeron.CommonContext;
import io.aeron.Publication;
import io.aeron.Subscription;
import io.aeron.driver.MediaDriver;
import io.aeron.driver.ThreadingMode;
import org.agrona.concurrent.UnsafeBuffer;
import org.agrona.concurrent.status.CountersManager;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.starquake.codec.DecodeResult;
import org.starquake.codec.LadderQuote;
import org.starquake.codec.VendorQuoteCodec;
import org.starquake.refdata.LpRegistry;
import org.starquake.refdata.PairRegistry;
import org.starquake.vendor.SimPair;
import org.starquake.vendor.VendorSimAgent;

import java.nio.ByteBuffer;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** The simulated vendor to the feed handler over real UDP. */
@Timeout(10)
class FeedHandlerUdpTest {
    private static final String VENDOR_CHANNEL = "aeron:udp?endpoint=localhost:40101";

    private final CountersManager manager = new CountersManager(
            new UnsafeBuffer(ByteBuffer.allocateDirect(16 * 1024)),
            new UnsafeBuffer(ByteBuffer.allocateDirect(4 * 1024)));
    private long now;

    @Test
    void translatesEveryLpForEveryPairWithoutLoss() {
        FeedCounters counters = new FeedCounters(manager);
        List<SimPair> pairs = List.of(
                new SimPair("EURUSD", -5, 108_500, 2),
                new SimPair("GBPUSD", -5, 127_000, 4),
                new SimPair("USDJPY", -3, 150_000, 3),
                new SimPair("AUDUSD", -5, 66_000, 3));

        try (MediaDriver driver = MediaDriver.launch(new MediaDriver.Context()
                .aeronDirectoryName(CommonContext.generateRandomDirName())
                .threadingMode(ThreadingMode.SHARED)
                .dirDeleteOnShutdown(true));
             Aeron aeron = Aeron.connect(new Aeron.Context().aeronDirectoryName(driver.aeronDirectoryName()));
             Subscription in = aeron.addSubscription(VENDOR_CHANNEL, 1001);
             Publication vendorOut = aeron.addPublication(VENDOR_CHANNEL, 1001);
             Subscription internal = aeron.addSubscription("aeron:ipc", 2001);
             Publication internalOut = aeron.addPublication("aeron:ipc", 2001)) {
            while (!vendorOut.isConnected() || !internalOut.isConnected() || !internal.isConnected()) {
                Thread.onSpinWait();
            }
            VendorSimAgent sim = new VendorSimAgent(vendorOut, pairs, List.of("LPAA", "LPBB", "LPCC"), 1L,
                    () -> now, 1_000, manager.newCounter("sent"), manager.newCounter("dropped"));
            FeedHandlerAgent feed = new FeedHandlerAgent(in, internalOut,
                    PairRegistry.DEFAULT, LpRegistry.DEFAULT, CleanseRules.DEFAULT, counters);

            VendorQuoteCodec codec = new VendorQuoteCodec();
            LadderQuote quote = new LadderQuote();
            Set<String> seen = new HashSet<>();
            int ticks = 24;
            for (int i = 0; i < ticks; i++) {
                sim.doWork();
                now += 1_000_000;
                while (counters.received.get() <= i) {
                    feed.doWork();
                }
            }
            // Everything was published above, so it is all waiting in the IPC log.
            while (internal.poll((buffer, offset, length, header) -> {
                assertEquals(DecodeResult.OK, codec.decode(buffer, offset, length, quote));
                seen.add(quote.pairId + "/" + quote.lpId);
            }, 10) > 0) {
                Thread.onSpinWait();
            }

            assertEquals(12, seen.size());
            assertEquals(ticks, counters.published.get());
            assertEquals(0, counters.ticksMissed.get());
        }
    }
}
