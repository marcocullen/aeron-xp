package org.starquake.rfqload;

import io.aeron.Aeron;
import io.aeron.ExclusivePublication;
import io.aeron.Publication;
import io.aeron.driver.MediaDriver;
import org.agrona.concurrent.UnsafeBuffer;
import org.starquake.FreePort;
import org.starquake.codec.ClientQuote;
import org.starquake.codec.ClientQuoteCodec;
import org.starquake.config.ClientListDigest;
import org.starquake.config.ClientListState;
import org.starquake.config.ClientListStateCodec;
import org.starquake.config.ClientRecord;
import org.starquake.config.ClientRecordCodec;
import org.starquake.config.ClientStreams;
import org.starquake.config.Overlay;
import org.starquake.refdata.ClientTier;
import org.starquake.refdata.PairRegistry;
import org.starquake.refdata.StandardBands;
import org.starquake.runtime.LowLatency;

import java.util.SplittableRandom;
import java.util.concurrent.locks.LockSupport;

/**
 * Plays the engine and the control service for a real RFQ service, on a thread of its own: quotes that keep changing
 * for every tier, a list of clients that is repeated, and changes to it.
 */
final class PlayedMarket implements AutoCloseable {
    private static final int[] ALLOWED = {1_000, 500, 100, 50};

    private final String tiersAddress = "localhost:" + FreePort.udp();
    private final String configAddress = "localhost:" + FreePort.udp();
    private final MediaDriver driver = MediaDriver.launch(LowLatency.driverContext().publicationTermBufferLength(1 << 20));
    private final Aeron aeron = Aeron.connect(new Aeron.Context().aeronDirectoryName(driver.aeronDirectoryName()));
    private final ExclusivePublication[] tiers = new ExclusivePublication[ClientTier.COUNT];
    private final ExclusivePublication config = aeron.addExclusivePublication(
            "aeron:udp?control-mode=dynamic|control=" + configAddress, ClientStreams.RECORDS_STREAM_ID);
    private final SplittableRandom random = new SplittableRandom(11);
    private final ClientRecord[] clients;
    private final ClientListDigest digest = new ClientListDigest();
    private final long[] sequences = new long[ClientTier.COUNT];
    private final UnsafeBuffer buffer = new UnsafeBuffer(new byte[2_048]);
    private final ClientQuote quote = new ClientQuote();
    private final int quotesPerSecond;
    private final int changesPerSecond;
    private final Thread thread = new Thread(this::run, "played-market");
    private volatile boolean stopped;

    PlayedMarket(int clientCount, int quotesPerSecond, int changesPerSecond) {
        this.quotesPerSecond = quotesPerSecond;
        this.changesPerSecond = changesPerSecond;
        for (int tier = 1; tier < ClientTier.COUNT; tier++) {
            tiers[tier] = aeron.addExclusivePublication("aeron:udp?control-mode=dynamic|control=" + tiersAddress,
                    ClientTier.of(tier).streamId);
        }
        clients = new ClientRecord[clientCount];
        for (int i = 0; i < clientCount; i++) {
            ClientRecord client = new ClientRecord();
            client.clientId = i + 1;
            client.tierId = i < 4 ? i + 1 : i % 10 < 6 ? 4 : 3;
            client.maxRequestsPerSecond = ALLOWED[client.tierId - 1];
            client.revision = 1;
            change(client);
            clients[i] = client;
            digest.onRecord(client.clientId, 0, 1);
        }
        thread.setDaemon(true);
        thread.start();
    }

    String quotesFrom() {
        return "aeron:udp?endpoint=localhost:0|control-mode=dynamic|control=" + tiersAddress;
    }

    String clientsFrom() {
        return "aeron:udp?endpoint=localhost:0|control-mode=dynamic|control=" + configAddress;
    }

    private void run() {
        long start = System.nanoTime();
        long quotes = 0;
        long records = 0;
        long changes = 0;
        long states = 0;
        while (!stopped) {
            double seconds = (System.nanoTime() - start) / 1e9;
            for (; quotes < seconds * quotesPerSecond; quotes++) {
                sendQuote((int) (quotes % 4) + 1, (int) (quotes / 4 % PairRegistry.DEFAULT.maxPairId()) + 1);
            }
            // The whole list in a second.
            for (; records < seconds * clients.length; records++) {
                send(clients[(int) (records % clients.length)]);
            }
            for (; changes < seconds * changesPerSecond; changes++) {
                ClientRecord client = clients[random.nextInt(clients.length)];
                digest.onRecord(client.clientId, client.revision, client.revision + 1);
                client.revision++;
                change(client);
                send(client);
            }
            for (; states < seconds * 4; states++) {
                sendState();
            }
            LockSupport.parkNanos(50_000);
        }
    }

    private void change(ClientRecord client) {
        change(client.general);
        client.removeAllOwn();
        if (random.nextBoolean()) {
            change(client.own(1 + random.nextInt(ClientRecord.MAX_PAIRS)));
        }
    }

    private void change(Overlay overlay) {
        overlay.enabled = true;
        overlay.markupTicks = random.nextInt(-20, 50);
        overlay.skewTicks = random.nextInt(-10, 11);
        overlay.minSpreadTicks = random.nextInt(1, 30);
        overlay.maxAmount = 25_000_000;
    }

    private void sendQuote(int tierId, int pairId) {
        long now = System.nanoTime();
        long tick = PairRegistry.DEFAULT.tickUnits(pairId);
        quote.sequence = ++sequences[tierId];
        quote.tierId = tierId;
        quote.pairId = pairId;
        quote.configRevision = 5;
        quote.sendTimeNanos = now;
        quote.newestReceiveTimeNanos = now - 30_000;
        quote.newestSourceTimeNanos = now - 80_000;
        quote.heldNanos = 10_000;
        quote.bandCount = StandardBands.COUNT;
        long mid = 100_000 + random.nextInt(1_000);
        for (int band = 0; band < quote.bandCount; band++) {
            quote.volumes[band] = StandardBands.volume(band);
            quote.bids[band] = (mid - tierId - band) * tick;
            quote.asks[band] = (mid + tierId + band + random.nextInt(2)) * tick;
        }
        offer(tiers[tierId], new ClientQuoteCodec().encode(quote, buffer, 0));
    }

    private void send(ClientRecord client) {
        offer(config, new ClientRecordCodec().encode(client, buffer, 0));
    }

    private void sendState() {
        ClientListState state = new ClientListState();
        state.clientCount = digest.clientCount();
        state.digest = digest.value();
        state.ready = true;
        new ClientListStateCodec().encode(state, buffer, 0);
        offer(config, ClientListStateCodec.ENCODED_LENGTH);
    }

    private void offer(ExclusivePublication to, int length) {
        if (to.offer(buffer, 0, length) == Publication.ADMIN_ACTION) {
            to.offer(buffer, 0, length);
        }
    }

    @Override
    public void close() throws InterruptedException {
        stopped = true;
        thread.join();
        aeron.close();
        driver.close();
    }
}
