package org.starquake.observe;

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
import org.starquake.feed.FeedCounters;
import org.starquake.feed.FeedHandlerAgent;
import org.starquake.refdata.LpRegistry;
import org.starquake.refdata.PairRegistry;
import org.starquake.vendor.SimPair;
import org.starquake.vendor.VendorSimAgent;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse.BodyHandlers;
import java.nio.ByteBuffer;
import java.nio.file.Path;
import java.util.Collections;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Simulator to feed handler to observation service to HTTP, with the reports going over real UDP. */
@Timeout(20)
class ObservationEndToEndTest {
    private static final String CHANNEL = "aeron:udp?endpoint=localhost:40110";
    private static final int TICKS = 1_000;

    private final CountersManager feedCounters = newCounters();
    private final CountersManager simCounters = newCounters();

    @Test
    void everyTickShowsUpInTheSnapshot() throws Exception {
        try (MediaDriver driver = MediaDriver.launch(new MediaDriver.Context()
                .aeronDirectoryName(CommonContext.generateRandomDirName())
                .threadingMode(ThreadingMode.SHARED)
                .dirDeleteOnShutdown(true));
             Aeron aeron = Aeron.connect(new Aeron.Context().aeronDirectoryName(driver.aeronDirectoryName()));
             ObservationService service = new ObservationService(aeron, CHANNEL, 0, Path.of("missing"));
             Observations observations = Observations.launch(aeron, "feed-handler-1", ProcessKind.FEED_HANDLER, CHANNEL,
                     feedCounters);
             Subscription in = aeron.addSubscription("aeron:ipc", 1001);
             Publication vendorOut = aeron.addPublication("aeron:ipc", 1001);
             Subscription internal = aeron.addSubscription("aeron:ipc", 2001);
             Publication internalOut = aeron.addPublication("aeron:ipc", 2001);
             HttpClient client = HttpClient.newHttpClient()) {
            FeedCounters counters = new FeedCounters(feedCounters);
            while (!in.isConnected() || !vendorOut.isConnected() || !internal.isConnected()
                    || !internalOut.isConnected()) {
                Thread.onSpinWait();
            }
            // Until the service has heard from it once, what it reports may be dropped.
            awaitSnapshot(client, service, "\"name\":\"feed-handler-1\"");

            VendorSimAgent sim = new VendorSimAgent(vendorOut, List.of(new SimPair("EURUSD", -5, 108_500, 2)),
                    List.of("LPAA"), 1L, SystemNanoClock.INSTANCE, 100_000, simCounters.newCounter("sent"),
                    simCounters.newCounter("dropped"));
            FeedHandlerAgent feed = new FeedHandlerAgent(1, in, internalOut, PairRegistry.DEFAULT, LpRegistry.DEFAULT,
                    SystemNanoClock.INSTANCE, counters, observations.feed());
            while (counters.published.get() < TICKS) {
                if (simCounters.getCounterValue(0) < TICKS) {
                    sim.doWork();
                }
                feed.doWork();
            }
            long published = counters.published.get();

            // The last few ticks may be in a later report than the counters that include them.
            String json = awaitSnapshot(client, service, "\"sinceStart\":{\"count\":" + published + ",");

            assertTrue(json.contains("\"published\":" + published), json);
            assertTrue(json.contains("\"lostRecords\":0"), json);
            Matcher counts = Pattern.compile("\"sinceStart\":\\{\"count\":(\\d+)").matcher(json);
            assertEquals(Collections.nCopies(ProcessKind.FEED_HANDLER.stages.size(), String.valueOf(published)),
                    counts.results().map(count -> count.group(1)).toList());
        }
    }

    private static String awaitSnapshot(HttpClient client, ObservationService service, String content)
            throws Exception {
        HttpRequest request = HttpRequest.newBuilder(
                URI.create("http://localhost:" + service.httpPort() + "/snapshot")).build();
        while (true) {
            String json = client.send(request, BodyHandlers.ofString()).body();
            if (json.contains(content)) {
                return json;
            }
            Thread.sleep(50);
        }
    }

    private static CountersManager newCounters() {
        return new CountersManager(new UnsafeBuffer(ByteBuffer.allocateDirect(16 * 1024)),
                new UnsafeBuffer(ByteBuffer.allocateDirect(4 * 1024)));
    }
}
