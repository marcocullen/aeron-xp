package org.starquake.control;

import io.aeron.Aeron;
import io.aeron.CommonContext;
import io.aeron.Publication;
import io.aeron.Subscription;
import io.aeron.driver.MediaDriver;
import io.aeron.driver.ThreadingMode;
import io.aeron.logbuffer.FragmentHandler;
import org.agrona.CloseHelper;
import org.agrona.concurrent.UnsafeBuffer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.starquake.codec.ClientQuote;
import org.starquake.codec.ClientQuoteCodec;
import org.starquake.codec.DecodeResult;
import org.starquake.codec.SendReason;
import org.starquake.config.ConfigPath;
import org.starquake.config.Configs;
import org.starquake.config.TierConfig;
import org.starquake.config.TierConfigCodec;
import org.starquake.refdata.ClientTier;
import org.starquake.refdata.PairRegistry;
import org.starquake.refdata.StandardBands;
import org.starquake.web.LatestSnapshot;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The control service's thread over real Aeron, one step at a time on a clock of our own. */
// On a thread of its own, or a loop that waits for what never comes would not be stopped.
@Timeout(value = 20, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class ControlAgentTest {
    private static final long START = 1_797_678_000_000L;
    private static final int CELLS = 28 * ClientTier.COUNT;

    @TempDir
    private Path directory;

    private final LatestSnapshot snapshots = new LatestSnapshot();
    private final List<TierConfig> heard = new ArrayList<>();
    private MediaDriver driver;
    private Aeron aeron;
    private ConfigStore store;
    private Publication config;
    private Subscription[] tiers;
    private ControlAgent agent;
    private long now;

    @BeforeEach
    void start() throws IOException {
        driver = MediaDriver.launch(new MediaDriver.Context()
                .aeronDirectoryName(CommonContext.generateRandomDirName())
                .threadingMode(ThreadingMode.SHARED)
                // So small that all cells do not fit at once.
                .ipcTermBufferLength(64 * 1024)
                .ipcPublicationTermWindowLength(4 * 1024)
                .dirDeleteOnShutdown(true));
        aeron = Aeron.connect(new Aeron.Context().aeronDirectoryName(driver.aeronDirectoryName()));
        store = ConfigStore.open(directory, PairRegistry.DEFAULT, () -> START);
        config = aeron.addPublication("aeron:ipc", ConfigPath.STREAM_ID);
        tiers = Arrays.stream(ClientTier.values())
                .map(tier -> aeron.addSubscription("aeron:ipc", tier.streamId)).toArray(Subscription[]::new);
        agent = new ControlAgent(store, config, tiers, PairRegistry.DEFAULT, snapshots, () -> now, () -> START);
    }

    @AfterEach
    void stop() {
        CloseHelper.closeAll(aeron, driver);
    }

    @Test
    void whoeverJoinsLateHearsEverythingWithinASecond() {
        Subscription first = subscribe();
        hear(first, CELLS);
        assertEquals(CELLS, cellsHeard(), "nobody was there before, so it was all still to be sent");

        Subscription late = subscribe();
        // Aeron lets it in where its driver last saw the first one, which may be a little behind.
        while (late.imageAtIndex(0).position() < config.position()) {
            late.poll((buffer, offset, length, header) -> { }, 100);
        }
        heard.clear();
        advance(999);
        step(first);
        step(late);
        assertEquals(0, heard.size());
        advance(1);
        hear(late, CELLS, first);
        assertEquals(CELLS, cellsHeard());
    }

    @Test
    void aChangeGoesOutAtOnceAndOvertakesTheRepeats() throws IOException {
        Subscription subscription = subscribe();
        hear(subscription, CELLS);
        heard.clear();
        advance(1_000);
        store.change(List.of(Configs.config(28, 4, START, 9)));

        hear(subscription, 1);
        assertEquals(9, heard.getFirst().skewTicks);
        hear(subscription, CELLS);
        assertEquals(CELLS, cellsHeard());
    }

    @Test
    void aLostMessageIsMadeGoodByTheNextRepeat() throws IOException {
        Subscription subscription = subscribe();
        hear(subscription, CELLS);
        store.change(List.of(Configs.config(5, 2, START, 9)));
        hear(subscription, CELLS + 1);
        // As if it had never come.
        heard.clear();
        step(subscription);
        assertEquals(0, heard.size());

        advance(1_000);
        hear(subscription, CELLS);
        assertTrue(heard.stream().anyMatch(cell -> cell.pairId == 5 && cell.tierId == 2 && cell.skewTicks == 9));
    }

    @Test
    void pushBackLosesNoChange() throws IOException {
        Subscription subscription = subscribe();
        // Nobody reads, until no more can be sent.
        long position;
        do {
            position = config.position();
            advance(1_000);
            agent.doWork();
        } while (config.position() != position);
        store.change(List.of(Configs.config(1, 1, START, 1)));
        agent.doWork();
        store.change(List.of(Configs.config(1, 1, START + 1, 2), Configs.config(2, 1, START, 3)));
        agent.doWork();
        assertEquals(position, config.position());

        while (heard.stream().noneMatch(cell -> cell.revision == START + 2 && cell.pairId == 2)) {
            step(subscription);
        }
        assertTrue(heard.stream().anyMatch(cell -> cell.pairId == 1 && cell.skewTicks == 2));
        assertTrue(heard.stream().noneMatch(cell -> cell.skewTicks == 1), "only the newest is worth sending");
    }

    @Test
    void showsWhatClientsAreSent() throws Exception {
        Publication gold = aeron.addPublication("aeron:ipc", ClientTier.GOLD.streamId);
        Publication house = aeron.addPublication("aeron:ipc", ClientTier.HOUSE.streamId);
        while (!gold.isConnected() || !house.isConnected() || !tiers[ClientTier.GOLD.id].isConnected()
                || !tiers[ClientTier.HOUSE.id].isConnected()) {
            Thread.onSpinWait();
        }
        agent.doWork();
        assertTrue(snapshot().contains("\"market\":null") && !snapshot().contains("\"market\":{"));

        for (int i = 0; i < 20; i++) {
            send(gold, ClientTier.GOLD, i < 5 ? SendReason.BREAKOUT : SendReason.INTERVAL);
        }
        send(house, ClientTier.HOUSE, SendReason.INTERVAL);
        // On a client's stream there can be nothing for another tier.
        send(gold, ClientTier.HOUSE, SendReason.INTERVAL);
        while (agent.doWork() > 0) {
            Thread.onSpinWait();
        }
        advance(1_000);
        agent.doWork();

        String json = snapshot();
        assertTrue(json.contains("\"id\":1,\"symbol\":\"EURUSD\",\"tickUnits\":1000,\"market\":{\"quote\":"
                + "[[100,200],null,null,null],\"ageMillis\":1000}"), json);
        assertTrue(json.contains("\"liveRevision\":77,\"quote\":[[100,200],null,null,null],\"ageMillis\":1000,"
                + "\"quotesPerSecond\":20.0,\"breakoutsPerSecond\":5.0}"), json);
        assertEquals(json.indexOf("\"liveRevision\":77"), json.lastIndexOf("\"liveRevision\":77"));
    }

    private void send(Publication publication, ClientTier tier, SendReason reason) {
        ClientQuote quote = new ClientQuote();
        quote.pairId = 1;
        quote.tierId = tier.id;
        quote.configRevision = 77;
        quote.sendReason = reason.id;
        quote.bandCount = 1;
        quote.volumes[0] = StandardBands.volume(0);
        quote.bids[0] = 100;
        quote.asks[0] = 200;
        UnsafeBuffer buffer = new UnsafeBuffer(new byte[512]);
        int length = new ClientQuoteCodec().encode(quote, buffer, 0);
        while (publication.offer(buffer, 0, length) < 0) {
            Thread.onSpinWait();
        }
    }

    private String snapshot() throws InterruptedException {
        return snapshots.awaitAfter(0).json();
    }

    private Subscription subscribe() {
        Subscription subscription = aeron.addSubscription("aeron:ipc", ConfigPath.STREAM_ID);
        while (!subscription.isConnected() || !config.isConnected()) {
            Thread.onSpinWait();
        }
        return subscription;
    }

    /** Goes on until this many messages have come. The others read along, or they would hold everybody up. */
    private void hear(Subscription subscription, int messages, Subscription... others) {
        while (heard.size() < messages) {
            step(subscription);
            for (Subscription other : others) {
                other.poll((buffer, offset, length, header) -> { }, 100);
            }
        }
    }

    private void step(Subscription subscription) {
        agent.doWork();
        TierConfigCodec codec = new TierConfigCodec();
        FragmentHandler handler = (buffer, offset, length, header) -> {
            TierConfig cell = new TierConfig();
            assertEquals(DecodeResult.OK, codec.decode(buffer, offset, length, cell));
            heard.add(cell);
        };
        subscription.poll(handler, 100);
    }

    private int cellsHeard() {
        HashSet<Integer> cells = new HashSet<>();
        heard.forEach(cell -> cells.add(ConfigStore.index(cell.pairId, cell.tierId)));
        return cells.size();
    }

    private void advance(long millis) {
        now += TimeUnit.MILLISECONDS.toNanos(millis);
    }
}
