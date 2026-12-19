package org.starquake.engine;

import io.aeron.Aeron;
import io.aeron.CommonContext;
import io.aeron.Publication;
import io.aeron.Subscription;
import io.aeron.driver.MediaDriver;
import io.aeron.driver.ThreadingMode;
import org.agrona.concurrent.SystemNanoClock;
import org.agrona.concurrent.UnsafeBuffer;
import org.agrona.concurrent.status.CountersManager;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.starquake.codec.ClientQuote;
import org.starquake.codec.SendReason;
import org.starquake.codec.VendorQuoteCodec;
import org.starquake.config.ConfigPath;
import org.starquake.config.Configs;
import org.starquake.config.TierConfig;
import org.starquake.config.TierConfigCodec;
import org.starquake.observe.EngineObserver;
import org.starquake.refdata.ClientTier;
import org.starquake.refdata.LpRegistry;
import org.starquake.refdata.PairRegistry;
import org.starquake.refdata.StandardBands;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The engine as {@link PricingMain} puts it together, with the desk's settings arriving over Aeron. */
@Timeout(20)
class ConfiguredPricingTest {
    private final UnsafeBuffer buffer = new UnsafeBuffer(ByteBuffer.allocateDirect(1024));
    private final CountersManager countersManager = new CountersManager(
            new UnsafeBuffer(ByteBuffer.allocateDirect(64 * 1024)),
            new UnsafeBuffer(ByteBuffer.allocateDirect(16 * 1024)));
    private final PricingCounters counters = new PricingCounters(countersManager);
    private final List<String> sent = new ArrayList<>();

    @Test
    void pricesNothingUntilItHearsTheDeskAndThenFollowsIt() {
        try (MediaDriver driver = MediaDriver.launch(new MediaDriver.Context()
                .aeronDirectoryName(CommonContext.generateRandomDirName())
                .threadingMode(ThreadingMode.SHARED)
                .dirDeleteOnShutdown(true));
             Aeron aeron = Aeron.connect(new Aeron.Context().aeronDirectoryName(driver.aeronDirectoryName()));
             Subscription feed = aeron.addSubscription("aeron:ipc", 1);
             Publication feedOut = aeron.addPublication("aeron:ipc", 1);
             Publication desk = aeron.addPublication("aeron:ipc", ConfigPath.STREAM_ID);
             ConfigPath path = ConfigPath.launch(aeron, "aeron:ipc", PairRegistry.DEFAULT, countersManager)) {
            while (!feed.isConnected() || !feedOut.isConnected() || !desk.isConnected()) {
                Thread.onSpinWait();
            }
            PricingAgent agent = new PricingAgent(new ShardConfig(1, 1), PairRegistry.DEFAULT,
                    LpRegistry.DEFAULT.maxLpId(), StandardBands.volumes(),
                    new PricingSteps(new BestPriceAggregator(StandardBands.COUNT), path.configs(),
                            Collections.nCopies(ClientTier.COUNT, this::record)),
                    SystemNanoClock.INSTANCE, EngineObserver.NONE, counters, feed);

            offer(feedOut, new VendorQuoteCodec().encode(
                    Quotes.quote(1, 1, Quotes.band(1_000_000, 108_500_000, 108_502_000)), buffer, 0));
            while (counters.accepted.get() == 0) {
                agent.doWork();
            }
            agent.doWork();
            assertTrue(sent.isEmpty(), sent.toString());

            configure(desk, Configs.config(1, 2, 7, 0));
            runUntilSent(agent, 1);
            configure(desk, Configs.config(1, 2, 8, 3));
            runUntilSent(agent, 2);

            assertEquals(List.of("GOLD 7 108500000/108502000", "GOLD 8 108503000/108505000"), sent);
        }
    }

    private boolean record(ClientQuote quote) {
        sent.add(ClientTier.of(quote.tierId) + " " + quote.configRevision + " "
                + quote.bids[0] + "/" + quote.asks[0]);
        assertEquals(SendReason.CONFIG.id, quote.sendReason);
        return true;
    }

    private void configure(Publication desk, TierConfig config) {
        new TierConfigCodec().encode(config, buffer, 0);
        offer(desk, TierConfigCodec.ENCODED_LENGTH);
    }

    private void offer(Publication publication, int length) {
        while (publication.offer(buffer, 0, length) < 0) {
            Thread.onSpinWait();
        }
    }

    private void runUntilSent(PricingAgent agent, int count) {
        while (sent.size() < count) {
            agent.doWork();
        }
    }
}
