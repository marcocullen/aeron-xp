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
import org.starquake.codec.ClientQuote;
import org.starquake.codec.ClientQuoteCodec;
import org.starquake.codec.DecodeResult;
import org.starquake.refdata.ClientTier;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

@Timeout(20)
class AeronQuotePublisherTest {
    // The smallest log Aeron allows, so that it fills up quickly.
    private static final String CHANNEL = "aeron:ipc?term-length=64k";

    private final PricingCounters counters = new PricingCounters(new CountersManager(
            new UnsafeBuffer(ByteBuffer.allocateDirect(32 * 1024)),
            new UnsafeBuffer(ByteBuffer.allocateDirect(8 * 1024))));
    private final ClientQuoteCodec codec = new ClientQuoteCodec();
    private final ClientQuote quote = new ClientQuote();
    private final List<Long> sequences = new ArrayList<>();
    private final ClientQuote received = new ClientQuote();

    private MediaDriver driver;
    private Aeron aeron;
    private Publication publication;
    private AeronQuotePublisher publisher;

    @BeforeEach
    void start() {
        driver = MediaDriver.launch(new MediaDriver.Context()
                .aeronDirectoryName(CommonContext.generateRandomDirName())
                .threadingMode(ThreadingMode.SHARED)
                .dirDeleteOnShutdown(true));
        aeron = Aeron.connect(new Aeron.Context().aeronDirectoryName(driver.aeronDirectoryName()));
        publication = aeron.addPublication(CHANNEL, ClientTier.PLATINUM.streamId);
        publisher = new AeronQuotePublisher(publication, () -> 77, counters);

        quote.pairId = 3;
        quote.newestReceiveTimeNanos = 70;
        quote.bandCount = 1;
        quote.volumes[0] = 1;
        quote.bids[0] = 100;
        quote.asks[0] = 110;
    }

    @AfterEach
    void stop() {
        aeron.close();
        driver.close();
    }

    @Test
    void refusesWithNobodyThereThenSendsWithoutAHoleInTheSequence() {
        assertFalse(publisher.publish(quote));
        assertFalse(publisher.publish(quote));
        assertEquals(2, counters.clientNotConnected.get());

        try (Subscription client = subscribe()) {
            assertTrue(publisher.publish(quote));
            drain(client);
        }

        assertEquals(List.of(1L), sequences);
        assertEquals(77, received.sendTimeNanos);
        assertEquals(70, received.newestReceiveTimeNanos);
        assertEquals(3, received.pairId);
        assertEquals(1, received.bandCount);
        assertEquals(100, received.bids[0]);
    }

    @Test
    void refusesWhenTheClientIsTooFarBehind() {
        try (Subscription client = subscribe()) {
            long sent = 0;
            while (publisher.publish(quote)) {
                sent++;
            }
            assertTrue(counters.clientBackPressured.get() > 0);
            assertEquals(0, counters.clientNotConnected.get());

            drain(client);
            while (!publisher.publish(quote)) {
                Thread.onSpinWait(); // the driver has yet to notice that there is room again
            }
            drain(client);

            assertEquals(sent + 1, sequences.size());
            assertEquals(sent + 1, sequences.getLast());
        }
    }

    @Test
    void aQuoteWithNoBandsGoesOutToo() {
        quote.bandCount = 0;
        try (Subscription client = subscribe()) {
            assertTrue(publisher.publish(quote));
            drain(client);
        }

        assertEquals(List.of(1L), sequences);
        assertEquals(0, received.bandCount);
    }

    private Subscription subscribe() {
        Subscription client = aeron.addSubscription(CHANNEL, ClientTier.PLATINUM.streamId);
        while (!publication.isConnected() || !client.isConnected()) {
            Thread.onSpinWait();
        }
        return client;
    }

    private void drain(Subscription client) {
        while (client.poll((buffer, offset, length, header) -> {
            assertEquals(DecodeResult.OK, codec.decode(buffer, offset, length, received));
            sequences.add(received.sequence);
        }, 10) > 0) {
            Thread.onSpinWait();
        }
    }
}
