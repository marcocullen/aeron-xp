package org.starquake.control;

import io.aeron.Aeron;
import io.aeron.AeronCounters;
import io.aeron.CommonContext;
import io.aeron.Publication;
import io.aeron.driver.MediaDriver;
import io.aeron.driver.ThreadingMode;
import org.agrona.CloseHelper;
import org.agrona.concurrent.SystemEpochClock;
import org.agrona.concurrent.UnsafeBuffer;
import org.agrona.concurrent.status.CountersManager;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.starquake.codec.ClientQuote;
import org.starquake.codec.ClientQuoteCodec;
import org.starquake.config.ConfigPath;
import org.starquake.config.ProductConfigs;
import org.starquake.config.TierConfig;
import org.starquake.refdata.ClientTier;
import org.starquake.refdata.PairRegistry;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpRequest.BodyPublishers;
import java.net.http.HttpResponse;
import java.net.http.HttpResponse.BodyHandlers;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.locks.LockSupport;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.starquake.control.Requests.CONFIG;
import static org.starquake.control.Requests.cell;
import static org.starquake.control.Requests.changes;
import static org.starquake.control.Requests.skewed;

/** The whole service over HTTP, with a pricing instance's side of the config path at the other end. */
// On a thread of its own, or a loop that waits for what never comes would not be stopped.
@Timeout(value = 20, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class ControlServiceTest {
    private static final String IPC = "aeron:ipc";

    @TempDir
    private Path directory;

    private final HttpClient client = HttpClient.newHttpClient();
    private MediaDriver driver;
    private Aeron aeron;
    private ConfigStore store;
    private ControlService service;

    @BeforeEach
    void start() throws IOException {
        driver = MediaDriver.launch(new MediaDriver.Context()
                .aeronDirectoryName(CommonContext.generateRandomDirName())
                .threadingMode(ThreadingMode.SHARED)
                .dirDeleteOnShutdown(true));
        aeron = Aeron.connect(new Aeron.Context().aeronDirectoryName(driver.aeronDirectoryName()));
        startService(IPC, IPC);
    }

    private void startService(String houseChannel, String clientChannel) throws IOException {
        store = ConfigStore.open(directory, PairRegistry.DEFAULT, SystemEpochClock.INSTANCE);
        service = new ControlService(aeron, IPC, houseChannel, clientChannel, store, PairRegistry.DEFAULT,
                new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), Path.of("missing"));
    }

    @AfterEach
    void stop() {
        client.shutdownNow();
        CloseHelper.closeAll(service, aeron, driver);
    }

    @Test
    void aChangeGetsToThePricingThreadAndItsQuotesComeBack() throws Exception {
        try (ConfigPath path = ConfigPath.launch(aeron, IPC, PairRegistry.DEFAULT, newCounters())) {
            ProductConfigs configs = path.configs();
            while (configs.get(28, 4) == null || configs.get(1, 0) == null) {
                apply(configs);
            }
            assertArrayEquals(new int[]{30, 38, 50, 70}, configs.get(28, 4).markupTicks, "CHFJPY, to Bronze");

            HttpResponse<String> response = post(changes(skewed("GBPUSD", 2, revision(2, 2), -12)));
            assertEquals(200, response.statusCode(), response.body());
            long revision = revision(2, 2);
            assertEquals("{\"revision\":" + revision + "}", response.body());

            while (configs.get(2, 2).revision < revision) {
                apply(configs);
            }
            assertEquals(-12, configs.get(2, 2).skewTicks);

            try (Publication gold = aeron.addPublication(IPC, ClientTier.GOLD.streamId)) {
                String live = "\"liveRevision\":" + revision + ",\"quote\":null,\"ageMillis\":";
                String json = snapshot();
                while (!json.contains(live)) {
                    sendEmptyQuote(gold, 2, ClientTier.GOLD, revision);
                    json = snapshot();
                }
                String cell = json.substring(json.indexOf(live));
                assertTrue(cell.matches("(?s)[^}]*\"quotesPerSecond\":[1-9].*"), cell);
            }
        }
    }

    @Test
    void aRepairedFileReachesAnInstanceThatKeptRunning() throws Exception {
        try (ConfigPath path = ConfigPath.launch(aeron, IPC, PairRegistry.DEFAULT, newCounters())) {
            ProductConfigs configs = path.configs();
            while (configs.get(1, 1) == null) {
                apply(configs);
            }
            service.close();
            Path file = directory.resolve("config.json");
            // The first cell is EURUSD Platinum.
            Files.writeString(file,
                    Files.readString(file).replaceFirst("\"skewTicks\" : 0", "\"skewTicks\" : 42"));
            startService(IPC, IPC);

            while (configs.get(1, 1).skewTicks != 42) {
                apply(configs);
            }
            assertEquals(revision(1, 1), configs.get(1, 1).revision);
        }
    }

    /** Over UDP, because only there it matters. Nobody needs to be at the control address. */
    @Test
    void readsAllTiersThroughOneSocket() throws IOException {
        service.close();
        startService("aeron:udp?endpoint=localhost:0",
                "aeron:udp?endpoint=localhost:0|control=localhost:40199|control-mode=dynamic");

        List<String> sockets = new ArrayList<>();
        aeron.countersReader().forEach((counterId, typeId, key, label) -> {
            if (typeId == AeronCounters.DRIVER_RECEIVE_CHANNEL_STATUS_TYPE_ID) {
                sockets.add(label);
            }
        });
        assertEquals(2, sockets.size(), "one for House and one for the tiers, but there are " + sockets);
    }

    @Test
    void acceptsAllOfARequestOrNothing() throws Exception {
        long revision = revision(1, 1);
        assertEquals(400, post(changes(skewed("EURUSD", 1, revision, 5), skewed("GBPUSD", 1, revision, 101)))
                .statusCode());
        HttpResponse<String> conflict =
                post(changes(skewed("EURUSD", 1, revision, 5), skewed("GBPUSD", 1, revision - 1, 5)));
        assertEquals(409, conflict.statusCode());
        assertEquals("{\"conflicts\":[{\"pair\":\"GBPUSD\",\"tier\":1,\"revision\":" + revision + "}]}",
                conflict.body());
        assertEquals(0, config(1, 1).skewTicks);

        assertEquals(200, post(changes(skewed("EURUSD", 1, revision, 5), skewed("GBPUSD", 1, revision, 5)))
                .statusCode());
        assertEquals(5, config(1, 1).skewTicks);
        assertEquals(revision(1, 1), revision(2, 1));
        assertEquals(409, post(changes(skewed("EURUSD", 1, revision, 6))).statusCode(), "somebody was faster");
    }

    @Test
    void saysWhatIsWrong() throws Exception {
        HttpResponse<String> response = post(changes(skewed("EURUSD", 1, 1, 101)));
        assertEquals(400, response.statusCode());
        assertEquals("{\"problems\":[{\"pair\":\"EURUSD\",\"tier\":1,\"field\":\"skewTicks\","
                + "\"text\":\"Skew must be within 100 ticks either way\"}]}", response.body());
        assertEquals("application/json", response.headers().firstValue("Content-Type").orElseThrow());

        response = post("{");
        assertEquals(400, response.statusCode());
        assertTrue(response.body().startsWith("{\"problems\":[{\"pair\":null,\"tier\":null,\"field\":null,\"text\":\""),
                response.body());
        assertEquals(400, post(changes(cell("EURUSD", 0, revision(1, 0), CONFIG))).statusCode(), "House is ours");
    }

    @Test
    void refusesWhatIsTooLargeOrNotJson() throws Exception {
        String request = changes(skewed("EURUSD", 1, revision(1, 1), 5));
        String largest = request + " ".repeat(ChangesHandler.MAX_BODY_BYTES - request.length());
        assertEquals(413, post(largest + " ").statusCode());
        assertEquals(415, send(request, "text/plain").statusCode());
        assertEquals(0, config(1, 1).skewTicks);
        assertEquals(200, send(largest, "application/json; charset=utf-8").statusCode());

        HttpResponse<String> get = client.send(HttpRequest.newBuilder(uri("/changes")).build(),
                BodyHandlers.ofString());
        assertEquals(405, get.statusCode());
        assertEquals(404, client.send(HttpRequest.newBuilder(uri("/changes/1")).build(), BodyHandlers.ofString())
                .statusCode());
    }

    /** Java's own client does not let us set these headers, so this speaks HTTP by hand. */
    @Test
    void anotherSitesPageCannotChangeAnything() throws Exception {
        String own = "localhost:" + service.httpPort();
        String request = changes(skewed("EURUSD", 1, revision(1, 1), 5));
        assertTrue(raw("evil.example", "http://evil.example", request).startsWith("HTTP/1.1 403"));
        String foreign = raw(own, "http://evil.example", request);
        assertTrue(foreign.startsWith("HTTP/1.1 403") && foreign.contains("{\"problems\":["), foreign);
        assertEquals(0, config(1, 1).skewTicks);
        assertTrue(raw(own, "http://" + own, request).startsWith("HTTP/1.1 200"));
        assertEquals(5, config(1, 1).skewTicks);
    }

    @Test
    void aChangeThatCannotBeSavedIsRefused() throws Exception {
        Path file = directory.resolve("config.json");
        Files.delete(file);
        Files.createDirectories(file.resolve("in the way"));
        assertEquals(500, post(changes(skewed("EURUSD", 1, revision(1, 1), 5))).statusCode());
        assertEquals(0, config(1, 1).skewTicks);
    }

    private static void apply(ProductConfigs configs) {
        if (configs.applyChanges(config -> { }) == 0) {
            LockSupport.parkNanos(100_000);
        }
    }

    private static void sendEmptyQuote(Publication publication, int pairId, ClientTier tier, long revision) {
        ClientQuote quote = new ClientQuote();
        quote.pairId = pairId;
        quote.tierId = tier.id;
        quote.configRevision = revision;
        UnsafeBuffer buffer = new UnsafeBuffer(new byte[256]);
        publication.offer(buffer, 0, new ClientQuoteCodec().encode(quote, buffer, 0));
    }

    private static CountersManager newCounters() {
        return new CountersManager(new UnsafeBuffer(ByteBuffer.allocateDirect(16 * 1024)),
                new UnsafeBuffer(ByteBuffer.allocateDirect(4 * 1024)));
    }

    private TierConfig config(int pairId, int tierId) {
        TierConfig config = store.cells()[ConfigStore.index(pairId, tierId)];
        assertNotNull(config);
        return config;
    }

    private long revision(int pairId, int tierId) {
        return config(pairId, tierId).revision;
    }

    private String raw(String host, String origin, String body) throws IOException {
        try (Socket socket = new Socket(InetAddress.getLoopbackAddress(), service.httpPort())) {
            socket.getOutputStream().write(("POST /changes HTTP/1.1\r\nHost: " + host + "\r\nOrigin: " + origin
                    + "\r\nContent-Type: application/json\r\nContent-Length: " + body.length()
                    + "\r\nConnection: close\r\n\r\n" + body).getBytes(StandardCharsets.UTF_8));
            return new String(socket.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    private String snapshot() throws Exception {
        return client.send(HttpRequest.newBuilder(uri("/snapshot")).build(), BodyHandlers.ofString()).body();
    }

    private HttpResponse<String> post(String body) throws Exception {
        return send(body, "application/json");
    }

    private HttpResponse<String> send(String body, String type) throws Exception {
        return client.send(HttpRequest.newBuilder(uri("/changes")).header("Content-Type", type)
                .POST(BodyPublishers.ofString(body)).build(), BodyHandlers.ofString());
    }

    private URI uri(String path) {
        return URI.create("http://localhost:" + service.httpPort() + path);
    }
}
