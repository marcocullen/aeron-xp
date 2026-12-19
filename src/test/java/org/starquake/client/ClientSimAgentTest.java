package org.starquake.client;

import io.aeron.Aeron;
import io.aeron.ChannelUri;
import io.aeron.CommonContext;
import io.aeron.Publication;
import io.aeron.Subscription;
import io.aeron.driver.MediaDriver;
import io.aeron.driver.ThreadingMode;
import org.agrona.concurrent.UnsafeBuffer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.starquake.codec.ClientQuote;
import org.starquake.codec.ClientQuoteCodec;
import org.starquake.refdata.ClientTier;
import org.starquake.runtime.Channels;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

@Timeout(10)
class ClientSimAgentTest {
    private final UnsafeBuffer buffer = new UnsafeBuffer(ByteBuffer.allocateDirect(1024));
    private final ClientQuoteCodec codec = new ClientQuoteCodec();
    private final List<String> lines = new ArrayList<>();
    private long now = 1;

    @Test
    void printsEachTiersRateAndItsPriceOfOnePairOnceASecond() {
        try (MediaDriver driver = launchDriver(); Aeron aeron = connect(driver)) {
            List<ClientSimAgent.Feed> feeds = new ArrayList<>();
            List<Publication> publications = new ArrayList<>();
            for (ClientTier tier : List.of(ClientTier.PLATINUM, ClientTier.BRONZE)) {
                Subscription subscription = aeron.addSubscription("aeron:ipc", tier.streamId);
                Publication publication = aeron.addPublication("aeron:ipc", tier.streamId);
                while (!subscription.isConnected() || !publication.isConnected()) {
                    Thread.onSpinWait();
                }
                feeds.add(new ClientSimAgent.Feed(tier, subscription));
                publications.add(publication);
            }
            ClientSimAgent agent = new ClientSimAgent(feeds, 1, "EURUSD", () -> now, lines::add);

            for (int i = 0; i < 4; i++) {
                send(publications.getFirst(), quote(1, 108_499_000 + i * 1_000));
            }
            send(publications.getLast(), quote(2, 127_000_000));
            runUntilIdle(agent);
            now += TimeUnit.SECONDS.toNanos(2);
            agent.doWork();
            send(publications.getLast(), quote(1, 0));
            runUntilIdle(agent);
            now += TimeUnit.SECONDS.toNanos(1);
            agent.doWork();

            assertEquals(List.of("EURUSD: Platinum 2/s 1.08502/1.08504 for 1000000 | Bronze 1/s nothing yet",
                    "EURUSD: Platinum 0/s 1.08502/1.08504 for 1000000 | Bronze 1/s no price"), lines);
        }
    }

    @Test
    void isAClientOfTheTiersItIsToldTo() {
        assertEquals(List.of(ClientTier.PLATINUM, ClientTier.BRONZE), ClientSimMain.parseTiers("1,4"));
        assertThrows(IllegalArgumentException.class, () -> ClientSimMain.parseTiers("0"), "House is for the desk only");
        assertThrows(IllegalArgumentException.class, () -> ClientSimMain.parseTiers("5"));
    }

    @Test
    void onlyAUdpChannelGetsATagAndEachCallAnotherOne() {
        try (MediaDriver driver = launchDriver(); Aeron aeron = connect(driver)) {
            assertEquals("aeron:ipc", Channels.onOneSocket(aeron, "aeron:ipc"));
            String udp = "aeron:udp?endpoint=localhost:0";
            assertNotEquals(Channels.onOneSocket(aeron, udp), Channels.onOneSocket(aeron, udp));
            String tagged = "aeron:udp?tags=7|endpoint=localhost:0";
            assertEquals(ChannelUri.parse(tagged), ChannelUri.parse(Channels.onOneSocket(aeron, tagged)));
        }
    }

    private static MediaDriver launchDriver() {
        return MediaDriver.launch(new MediaDriver.Context()
                .aeronDirectoryName(CommonContext.generateRandomDirName())
                .threadingMode(ThreadingMode.SHARED)
                .dirDeleteOnShutdown(true));
    }

    private static Aeron connect(MediaDriver driver) {
        return Aeron.connect(new Aeron.Context().aeronDirectoryName(driver.aeronDirectoryName()));
    }

    /** @param bid 0 for a quote that tells the client to stop */
    private static ClientQuote quote(int pairId, long bid) {
        ClientQuote quote = new ClientQuote();
        quote.pairId = pairId;
        quote.bandCount = bid == 0 ? 0 : 1;
        quote.volumes[0] = 1_000_000;
        quote.bids[0] = bid;
        quote.asks[0] = bid + 2_000;
        return quote;
    }

    private void send(Publication publication, ClientQuote quote) {
        int length = codec.encode(quote, buffer, 0);
        while (publication.offer(buffer, 0, length) < 0) {
            Thread.onSpinWait();
        }
    }

    private static void runUntilIdle(ClientSimAgent agent) {
        while (agent.doWork() > 0) {
            Thread.onSpinWait();
        }
    }
}
