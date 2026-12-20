package org.starquake.control;

import io.aeron.Aeron;
import io.aeron.AeronCounters;
import io.aeron.CommonContext;
import io.aeron.Publication;
import io.aeron.Subscription;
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
import org.starquake.config.ClientListDigest;
import org.starquake.config.ClientListState;
import org.starquake.config.ClientListStateCodec;
import org.starquake.config.ClientRecord;
import org.starquake.config.ClientRecordCodec;
import org.starquake.config.ClientStreams;
import org.starquake.config.ConfigPath;
import org.starquake.config.ProductConfigs;
import org.starquake.config.TierConfig;
import org.starquake.json.JsonPost;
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
import java.util.stream.Stream;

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
    private ClientStore clients;
    private ControlService service;

    @BeforeEach
    void start() throws IOException {
        driver = MediaDriver.launch(new MediaDriver.Context()
                .aeronDirectoryName(CommonContext.generateRandomDirName())
                .threadingMode(ThreadingMode.SHARED)
                // The default takes 192 MB of shared memory for each stream.
                .ipcTermBufferLength(1024 * 1024)
                .dirDeleteOnShutdown(true));
        aeron = Aeron.connect(new Aeron.Context().aeronDirectoryName(driver.aeronDirectoryName()));
        startService(IPC, IPC);
    }

    private void startService(String houseChannel, String clientChannel) throws IOException {
        store = ConfigStore.open(directory, PairRegistry.DEFAULT, SystemEpochClock.INSTANCE);
        clients = ClientStore.open(directory, PairRegistry.DEFAULT, SystemEpochClock.INSTANCE);
        service = new ControlService(aeron, IPC, houseChannel, clientChannel, IPC, store, clients, PairRegistry.DEFAULT,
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
        String largest = request + " ".repeat(JsonPost.MAX_BODY_BYTES - request.length());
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

    @Test
    void aClientsChangeGetsToAnInstanceWhichThePageIsTold() throws Exception {
        try (Subscription records = aeron.addSubscription(IPC, ClientStreams.RECORDS_STREAM_ID);
             Publication reports = aeron.addPublication(IPC, ClientStreams.INSTANCES_STREAM_ID)) {
            while (!records.isConnected()) {
                LockSupport.parkNanos(100_000);
            }
            HttpResponse<String> response = postClients(ClientRequests.changes(
                    ClientRequests.skewed(4_999, clients.client(4_999).revision, -12)));
            assertEquals(200, response.statusCode(), response.body());
            long revision = clients.client(4_999).revision;
            assertEquals("{\"revision\":" + revision + "}", response.body());

            ClientRecord heard = new ClientRecord();
            ClientRecordCodec codec = new ClientRecordCodec();
            while (heard.revision != revision) {
                records.poll((buffer, offset, length, header) -> codec.decode(buffer, offset, length, heard), 1);
            }
            assertEquals(-12, heard.general.skewTicks);
            assertEquals(4_999, heard.clientId);

            // What an instance with everything would say, well before the service has sent it all.
            ClientListDigest digest = new ClientListDigest();
            for (ClientRecord client : clients.clients()) {
                digest.onRecord(client.clientId, 0, client.revision);
            }
            ClientListState state = new ClientListState();
            state.instanceId = 7;
            state.clientCount = digest.clientCount();
            state.digest = digest.value();
            UnsafeBuffer buffer = new UnsafeBuffer(new byte[ClientListStateCodec.ENCODED_LENGTH]);
            new ClientListStateCodec().encode(state, buffer, 0);
            HttpResponse<Stream<String>> events = client.send(HttpRequest.newBuilder(uri("/clients/events")).build(),
                    BodyHandlers.ofLines());
            assertEquals("text/event-stream", events.headers().firstValue("Content-Type").orElseThrow());
            try (Stream<String> lines = events.body()) {
                // It reports as long as it runs, or on a slow machine it would have gone silent by now.
                String event = lines.peek(line -> reports.offer(buffer)).filter(line -> line.contains("\"live\":true"))
                        .findFirst().orElseThrow();
                assertTrue(event.startsWith("data: {") && event.contains("\"instance\":7"), event);
                assertTrue(event.contains("\"revision\":" + revision), event);
            }
        }
    }

    @Test
    void findsClientsByTextOrByIds() throws Exception {
        String found = get("/clients?find=platinum%20client%2010").body();
        assertTrue(found.startsWith("{\"total\":5000,\"matched\":3,"), found);
        assertTrue(found.contains("{\"id\":101,\"name\":\"Platinum client 101\",\"tier\":1,\"revision\":"), found);
        assertTrue(get("/clients").body().startsWith("{\"total\":5000,\"matched\":5000,"));

        String some = get("/clients?ids=4999,3,3,6000").body();
        assertTrue(some.startsWith("{\"total\":5000,\"matched\":2,"), some);
        assertTrue(some.indexOf("\"id\":3,") > 0 && some.indexOf("\"id\":3,") < some.indexOf("\"id\":4999,"), some);
        for (String bad : List.of("", "x", "1,", "1,-2", "99999999999", "1" + ",1".repeat(50))) {
            assertEquals(400, get("/clients?ids=" + bad).statusCode(), bad);
        }
        assertEquals(404, get("/clients/1").statusCode());
        assertEquals(405, postTo("/clients", "{}", "application/json").statusCode());
        assertEquals(405, get("/clients/changes").statusCode());
    }

    @Test
    void acceptsAllChangesToClientsOrNone() throws Exception {
        long revision = clients.client(1).revision;
        HttpResponse<String> outOfLimits = postClients(ClientRequests.changes(
                ClientRequests.skewed(1, revision, 5), ClientRequests.skewed(2, revision, 101)));
        assertEquals(400, outOfLimits.statusCode());
        assertEquals("{\"problems\":[{\"client\":2,\"pair\":null,\"field\":\"skewTicks\","
                + "\"text\":\"Skew must be within 100 ticks either way\"}]}", outOfLimits.body());
        HttpResponse<String> conflict = postClients(ClientRequests.changes(
                ClientRequests.skewed(1, revision, 5), ClientRequests.skewed(2, revision - 1, 5)));
        assertEquals(409, conflict.statusCode());
        assertEquals("{\"conflicts\":[{\"id\":2,\"revision\":" + revision + "}]}", conflict.body());
        assertEquals(413, postClients(" ".repeat(JsonPost.MAX_BODY_BYTES + 1)).statusCode());
        assertEquals(415, postTo("/clients/changes", "{}", "text/plain").statusCode());
        assertEquals(revision, clients.client(1).revision);

        Path log = directory.resolve("clients-changes.jsonl");
        Files.delete(log);
        Files.createDirectories(log.resolve("in the way"));
        String good = ClientRequests.changes(ClientRequests.skewed(1, revision, 5),
                ClientRequests.skewed(2, revision, 5));
        assertEquals(500, postClients(good).statusCode());
        assertEquals(revision, clients.client(1).revision);
        Files.delete(log.resolve("in the way"));
        Files.delete(log);

        assertEquals(200, postClients(good).statusCode());
        assertEquals(5, clients.client(2).general.skewTicks);
        assertEquals(clients.client(1).revision, clients.client(2).revision);
        assertEquals(409, postClients(good).statusCode(), "somebody was faster");
    }

    @Test
    void anotherSitesPageCannotSeeOrChangeClients() throws Exception {
        String own = "localhost:" + service.httpPort();
        long revision = clients.client(1).revision;
        String request = ClientRequests.changes(ClientRequests.skewed(1, revision, 5));
        assertTrue(raw("POST /clients/changes", "evil.example", "http://evil.example", request)
                .startsWith("HTTP/1.1 403"));
        assertTrue(raw("POST /clients/changes", own, "http://evil.example", request).startsWith("HTTP/1.1 403"));
        assertTrue(raw("GET /clients", own, "http://evil.example", "").startsWith("HTTP/1.1 403"));
        assertTrue(raw("GET /clients/events", "evil.example", "http://evil.example", "")
                .startsWith("HTTP/1.1 403"));
        assertEquals(revision, clients.client(1).revision);
        assertTrue(raw("POST /clients/changes", own, "http://" + own, request).startsWith("HTTP/1.1 200"));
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
        return raw("POST /changes", host, origin, body);
    }

    private String raw(String what, String host, String origin, String body) throws IOException {
        try (Socket socket = new Socket(InetAddress.getLoopbackAddress(), service.httpPort())) {
            socket.getOutputStream().write((what + " HTTP/1.1\r\nHost: " + host + "\r\nOrigin: " + origin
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

    private HttpResponse<String> postClients(String body) throws Exception {
        return postTo("/clients/changes", body, "application/json");
    }

    private HttpResponse<String> get(String path) throws Exception {
        return client.send(HttpRequest.newBuilder(uri(path)).build(), BodyHandlers.ofString());
    }

    private HttpResponse<String> send(String body, String type) throws Exception {
        return postTo("/changes", body, type);
    }

    private HttpResponse<String> postTo(String path, String body, String type) throws Exception {
        return client.send(HttpRequest.newBuilder(uri(path)).header("Content-Type", type)
                .POST(BodyPublishers.ofString(body)).build(), BodyHandlers.ofString());
    }

    private URI uri(String path) {
        return URI.create("http://localhost:" + service.httpPort() + path);
    }
}
