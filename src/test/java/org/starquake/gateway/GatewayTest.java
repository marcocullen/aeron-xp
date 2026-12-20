package org.starquake.gateway;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.aeron.Aeron;
import io.aeron.ExclusivePublication;
import io.aeron.driver.MediaDriver;
import org.agrona.CloseHelper;
import org.agrona.concurrent.UnsafeBuffer;
import org.agrona.concurrent.status.CountersManager;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.starquake.FreePort;
import org.starquake.config.ClientRecord;
import org.starquake.config.ClientRecordCodec;
import org.starquake.config.ClientStreams;
import org.starquake.refdata.CurrencyCode;
import org.starquake.refdata.PairRegistry;
import org.starquake.rfq.AeronRfqClient;
import org.starquake.rfq.FakeRfqService;
import org.starquake.rfq.RfqAnswer;
import org.starquake.rfq.RfqChannels;
import org.starquake.rfq.RfqReason;
import org.starquake.rfq.RfqRequest;
import org.starquake.rfq.RfqStatus;
import org.starquake.rfq.Side;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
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
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The whole gateway over HTTP, with two instances over real response channels that answer as told. */
@Timeout(value = 30, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class GatewayTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String CONFIG = "aeron:ipc";
    private static final String REQUEST = """
            {"clientId":2,"pair":null,"baseCurrency":"EUR","side":"SELL","amount":10000000,
            "maxSpreadMilliBps":0,"maxQuoteAgeMillis":0,"maxResults":3}""";

    @TempDir
    private Path files;

    private final HttpClient client = HttpClient.newHttpClient();
    private final MediaDriver driver = MediaDriver.launch(RfqChannels.driverContext()
            .ipcTermBufferLength(64 * 1024)
            // So that an instance that is gone is noticed sooner than after 5 and 10 s.
            .publicationConnectionTimeoutNs(500_000_000).imageLivenessTimeoutNs(1_000_000_000));
    private final Aeron aeron = Aeron.connect(new Aeron.Context().aeronDirectoryName(driver.aeronDirectoryName()));
    private final List<FakeRfqService> services = new ArrayList<>(List.of(instance(1), instance(2)));
    private Gateway gateway;

    @BeforeEach
    void start() throws IOException {
        Files.createDirectories(files.resolve("rfq"));
        Files.writeString(files.resolve("rfq/index.html"), "the page");
        gateway = new Gateway(aeron, services.stream().map(service -> service.at).toList(), CONFIG, PairRegistry.DEFAULT,
                new CountersManager(new UnsafeBuffer(ByteBuffer.allocateDirect(16 * 1024)),
                        new UnsafeBuffer(ByteBuffer.allocateDirect(4 * 1024))),
                () -> { }, new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), files);
        await(() -> gateway.connectedInstances() == 2 && services.stream().allMatch(service -> service.hasSessions(1)));
    }

    @AfterEach
    void stop() {
        client.shutdownNow();
        CloseHelper.closeAll(gateway, aeron, driver);
        services.forEach(FakeRfqService::close);
    }

    @Test
    void theRequestArrivesAsItWasMadeAndTheAnswerComesBack() throws Exception {
        List<RfqRequest> arrived = new ArrayList<>();
        answerWith((service, request) -> {
            arrived.add(request);
            return inTime(service.quoted(request));
        });

        HttpResponse<String> response = quote(REQUEST);

        assertEquals(200, response.statusCode());
        RfqRequest request = arrived.getFirst();
        assertEquals(2, request.clientId);
        assertEquals(RfqRequest.ANY_PAIR, request.pairId);
        assertEquals("EUR", CurrencyCode.text(request.baseCurrency));
        assertEquals(Side.SELL.id, request.side);
        assertEquals(10_000_000, request.amount);
        assertEquals(3, request.maxResults);

        JsonNode answer = JSON.readTree(response.body());
        assertEquals("QUOTED", answer.get("status").textValue());
        assertTrue(answer.get("reason").isNull());
        assertEquals(1, answer.get("attempts").intValue());
        JsonNode match = answer.get("matches").get(0);
        assertEquals("EURUSD", match.get("pair").textValue());
        assertEquals(10_000_000, match.get("amount").longValue());
        // The parts are nested, so the page can take one from the other.
        long gatewayNanos = answer.get("gatewayNanos").longValue();
        long roundTrip = answer.get("roundTripNanos").longValue();
        long service = answer.get("serviceNanos").longValue();
        assertEquals(1_000, service);
        assertTrue(gatewayNanos > roundTrip && roundTrip > service, response.body());
        JsonNode journey = match.get("journey");
        assertEquals(5_000, journey.get("shelfNanos").longValue());
        assertEquals(match.get("ageNanos").longValue(), 5_000 + 1_000 + journey.get("flightNanos").longValue());
    }

    @Test
    void everyStatusAndReasonGetsToThePageWith200() throws Exception {
        for (RfqStatus status : RfqStatus.values()) {
            for (RfqReason reason : RfqReason.values()) {
                answerWith((service, request) -> {
                    RfqAnswer answer = service.answer(request, status);
                    answer.reason = reason.id;
                    return answer;
                });
                HttpResponse<String> response = quote(REQUEST);
                assertEquals(200, response.statusCode());
                JsonNode answer = JSON.readTree(response.body());
                assertEquals(status.name(), answer.get("status").textValue());
                assertEquals(reason == RfqReason.NONE ? null : reason.name(), answer.get("reason").textValue());
                assertEquals(status == RfqStatus.NOT_READY ? 2 : 1, answer.get("attempts").intValue());
                assertEquals(0, answer.get("matches").size());
            }
        }
    }

    @Test
    void theOtherInstanceAnswersWhenOneSaysNothing() throws Exception {
        int[] first = new int[1];
        for (int i = 0; i < 2; i++) {
            FakeRfqService service = services.get(i);
            int id = i + 1;
            service.behaviour = (request, session) -> {
                if (first[0] == 0) {
                    first[0] = id;
                } else if (first[0] != id) {
                    session.send(service.quoted(request));
                }
            };
        }
        JsonNode answer = JSON.readTree(quote(REQUEST).body());
        assertEquals(2, answer.get("attempts").intValue());
        assertEquals(3 - first[0], answer.get("instance").intValue());
        assertTrue(answer.get("gatewayNanos").longValue() > 250_000_000, "the first attempt is in it");
        assertTrue(answer.get("roundTripNanos").longValue() < 250_000_000, "and not in this");
    }

    @Test
    void nobodyAnswers() throws Exception {
        services.forEach(service -> service.behaviour = (request, session) -> { });
        HttpResponse<String> response = quote(REQUEST);
        assertEquals(504, response.statusCode());
        JsonNode answer = JSON.readTree(response.body());
        assertEquals("NO_ANSWER", answer.get("status").textValue());
        assertEquals(2, answer.get("attempts").intValue());
        assertTrue(answer.get("gatewayNanos").longValue() >= 500_000_000);
    }

    @Test
    void withBothInstancesGoneItSaysSoAtOnce() throws Exception {
        services.forEach(FakeRfqService::close);
        services.clear();
        JsonNode answer;
        do {
            HttpResponse<String> response = quote(REQUEST);
            assertEquals(504, response.statusCode());
            answer = JSON.readTree(response.body());
            assertEquals("NO_ANSWER", answer.get("status").textValue());
        } while (answer.get("attempts").intValue() > 0);
        assertTrue(answer.get("gatewayNanos").longValue() < 250_000_000, "nobody to wait for");
    }

    @Test
    void whatCannotBeShownRightIsNotShown() throws Exception {
        answerWith((service, request) -> {
            RfqAnswer answer = service.quoted(request);
            answer.asks[0] = QuoteAnswer.MAX_WHOLE + 1;
            return answer;
        });
        assertRefused(502, null, quote(REQUEST));
        answerWith((service, request) -> {
            RfqAnswer answer = service.quoted(request);
            answer.pairIds[0] = 29;
            return answer;
        });
        assertRefused(502, null, quote(REQUEST));
        answerWith((service, request) -> service.quoted(request));
        assertEquals(200, quote(REQUEST).statusCode(), "and the next one is");
    }

    @Test
    void badInputNeverReachesAnInstance() throws Exception {
        assertRefused(400, null, quote("{"));
        assertRefused(400, null, quote("[]"));
        assertRefused(400, "tier", quote(REQUEST.replace("\"clientId\"", "\"tier\":1,\"clientId\"")));
        assertRefused(400, "amount", quote(REQUEST.replace("10000000", "1.5")));
        assertRefused(413, null, quote(REQUEST + " ".repeat(GatewayHandlers.MAX_BODY_BYTES)));
        assertEquals(200, quote(REQUEST + " ".repeat(GatewayHandlers.MAX_BODY_BYTES - REQUEST.length())).statusCode());
        assertRefused(415, null, send(post(REQUEST).setHeader("Content-Type", "text/plain")));
        assertRefused(405, null, send(request("/quotes").GET()));
        assertRefused(405, null, send(request("/clients").POST(BodyPublishers.noBody())));
        assertRefused(404, null, send(request("/quotes/1").GET()));
        assertRefused(404, null, send(request("/clients/1").GET()));
        assertEquals(1, services.stream().mapToLong(service -> service.requestCount).sum());
    }

    @Test
    void anotherSitesPageIsRefused() throws Exception {
        assertRefused(403, null, send(post(REQUEST).setHeader("Origin", "http://example.com")));
        assertRefused(403, null, send(request("/clients").setHeader("Origin", "null").GET()));
        // A site whose name has been pointed at this machine.
        assertTrue(raw("GET /clients HTTP/1.1\r\nHost: example.com\r\nConnection: close\r\n\r\n").contains(" 403 "));
        assertEquals(200, send(request("/clients").setHeader("Origin", "http://localhost:" + gateway.httpPort()).GET())
                .statusCode());
        assertEquals(0, services.stream().mapToLong(service -> service.requestCount).sum());
    }

    @Test
    void servesThePageAndLeadsToIt() throws Exception {
        HttpResponse<String> root = send(request("/").GET());
        assertEquals(302, root.statusCode());
        assertEquals("/rfq/", root.headers().firstValue("Location").orElseThrow());
        assertEquals("the page", send(request("/rfq/").GET()).body());
        assertEquals(404, send(request("/events").GET()).statusCode(), "there are none here");
    }

    @Test
    void manyAtOnceEachGetTheirOwnAnswerAndOneTooManyIsTurnedAway() throws Exception {
        List<Runnable> answers = new ArrayList<>();
        services.forEach(service -> service.behaviour =
                (request, session) -> answers.add(() -> session.send(service.quoted(request))));
        List<CompletableFuture<HttpResponse<String>>> waiting = new ArrayList<>();
        for (int i = 1; i <= GatewayAgent.MAX_WAITING; i++) {
            waiting.add(sendAsync(post(REQUEST.replace("10000000", String.valueOf(i)))));
        }
        // Some may be asked twice before all are here, as a test has no hold on the time.
        await(() -> answers.size() >= GatewayAgent.MAX_WAITING);
        HttpResponse<String> oneMore = send(post(REQUEST));
        answers.reversed().forEach(Runnable::run);
        services.forEach(service -> service.behaviour = (request, session) -> session.send(service.quoted(request)));

        for (int i = 1; i <= waiting.size(); i++) {
            JsonNode answer = JSON.readTree(served(waiting.get(i - 1)).body());
            assertEquals(i, answer.get("matches").get(0).get("amount").intValue());
        }
        assertRefused(503, null, oneMore);
        assertEquals(200, quote(REQUEST).statusCode(), "there is room again");
    }

    @Test
    void aClientThatHangsUpLeavesRoomForTheNext() throws Exception {
        long[] asked = new long[1];
        services.forEach(service -> service.behaviour = (request, session) -> asked[0]++);
        for (int i = 0; i < GatewayAgent.MAX_WAITING; i++) {
            try (Socket socket = new Socket(InetAddress.getLoopbackAddress(), gateway.httpPort())) {
                socket.getOutputStream().write(("POST /quotes HTTP/1.1\r\nHost: localhost\r\nContent-Type: application/json\r\n"
                        + "Content-Length: " + REQUEST.length() + "\r\n\r\n" + REQUEST).getBytes(StandardCharsets.UTF_8));
            }
        }
        await(() -> asked[0] >= GatewayAgent.MAX_WAITING);
        answerWith((service, request) -> service.quoted(request));
        HttpResponse<String> response;
        do {
            response = quote(REQUEST);
        } while (response.statusCode() == 503);
        assertEquals(200, response.statusCode());
    }

    @Test
    void nobodyIsLeftWaitingWhenItStops() throws Exception {
        long[] asked = new long[1];
        services.forEach(service -> service.behaviour = (request, session) -> asked[0]++);
        List<CompletableFuture<HttpResponse<String>>> waiting = new ArrayList<>();
        for (int i = 0; i < 20; i++) {
            waiting.add(sendAsync(post(REQUEST)));
        }
        await(() -> asked[0] >= 20);
        long start = System.nanoTime();
        gateway.close();
        for (CompletableFuture<HttpResponse<String>> each : waiting) {
            try {
                assertRefused(503, null, each.get(5, TimeUnit.SECONDS));
            } catch (ExecutionException e) {
                // Cut off before the answer was out, which the page takes for a gateway that is down. So it is.
                assertTrue(e.getCause() instanceof IOException, e.toString());
            }
        }
        assertTrue(System.nanoTime() - start < TimeUnit.SECONDS.toNanos(4));
        assertThrows(IOException.class, () -> send(request("/clients").GET()));
    }

    @Test
    void clientsAreFoundByNameAndId() throws Exception {
        assertEquals(0, clients("").get("total").intValue(), "none heard of yet");
        try (ExclusivePublication control = aeron.addExclusivePublication(CONFIG, ClientStreams.RECORDS_STREAM_ID)) {
            for (int id = 120; id >= 1; id--) {
                say(control, id, 1 + id % 4, 1, "Client %d of 7".formatted(id));
            }
            say(control, 121, 0, 1, "House is nobody's tier");
            while (clients("").get("total").intValue() < 120) {
                Thread.onSpinWait();
            }
            JsonNode all = clients("");
            assertEquals(120, all.get("total").intValue());
            assertEquals(50, all.get("clients").size());
            assertEquals(1, all.get("clients").get(0).get("id").intValue());
            assertEquals(28, all.get("pairs").size());
            assertEquals(4, all.get("tiers").size());
            JsonNode found = clients("%20CLIENT+99%20").get("clients");
            assertEquals("[{\"id\":99,\"name\":\"Client 99 of 7\",\"tier\":4}]", found.toString());
            assertEquals(120, clients("7").get("matched").intValue(), "in every name");
            assertEquals(0, clients("%3Cb%3E").get("matched").intValue());

            say(control, 99, 4, 2, "Zürich <b>99</b>");
            say(control, 98, 4, 0, "no revision");
            while (clients("z%C3%BCRICH").get("matched").intValue() == 0) {
                Thread.onSpinWait();
            }
            assertEquals("Client 98 of 7", clients("98").get("clients").get(0).get("name").textValue());
            assertNull(clients("").get("limits"), "what the desk sets is not for this page");
        }
    }

    // --- Helpers

    /** With the smallest buffers there are: tests run side by side, and shared memory is the machine's. */
    private static FakeRfqService instance(int id) {
        return new FakeRfqService(id, new AeronRfqClient.Instance(
                "aeron:udp?term-length=64k|endpoint=localhost:" + FreePort.udp(),
                "aeron:udp?term-length=64k|control-mode=response|control=localhost:" + FreePort.udp()));
    }

    private interface Answer {
        RfqAnswer to(FakeRfqService service, RfqRequest request);
    }

    private void answerWith(Answer answer) {
        services.forEach(service -> service.behaviour =
                (request, session) -> session.send(answer.to(service, request)));
    }

    /** With times that fit together, on the clock of this machine. */
    private static RfqAnswer inTime(RfqAnswer answer) {
        long now = System.nanoTime();
        // Begun after it was asked: the request took longer than this to get here.
        answer.sendTimeNanos = now;
        answer.startTimeNanos = now - 1_000;
        answer.storeTimeNanos[0] = now - 6_000;
        answer.quoteSendTimeNanos[0] = now - 7_000;
        answer.newestReceiveTimeNanos[0] = now - 9_000;
        answer.newestSourceTimeNanos[0] = now - 10_000;
        return answer;
    }

    private static void say(ExclusivePublication control, int id, int tier, long revision, String name) {
        ClientRecord record = new ClientRecord();
        record.clientId = id;
        record.tierId = tier;
        record.revision = revision;
        record.maxRequestsPerSecond = 1;
        record.general.minSpreadTicks = 1;
        record.general.maxAmount = 1;
        record.name(name);
        UnsafeBuffer message = new UnsafeBuffer(new byte[1_024]);
        int length = new ClientRecordCodec().encode(record, message, 0);
        while (control.offer(message, 0, length) < 0) {
            Thread.onSpinWait();
        }
    }

    private JsonNode clients(String find) throws Exception {
        HttpResponse<String> response = send(request("/clients?find=" + find).GET());
        assertEquals(200, response.statusCode());
        return JSON.readTree(response.body());
    }

    private static void assertRefused(int status, String field, HttpResponse<String> response) throws IOException {
        assertEquals(status, response.statusCode(), response.body());
        JsonNode problems = JSON.readTree(response.body()).get("problems");
        assertFalse(problems.get(0).get("text").textValue().isBlank());
        assertEquals(field, problems.get(0).get("field").textValue());
    }

    private HttpResponse<String> quote(String body) throws Exception {
        return served(sendAsync(post(body)));
    }

    /** The instances take their turns until it is here. */
    private HttpResponse<String> served(CompletableFuture<HttpResponse<String>> response) throws Exception {
        await(response::isDone);
        return response.get();
    }

    private void await(BooleanSupplier condition) {
        while (!condition.getAsBoolean()) {
            services.forEach(FakeRfqService::serve);
            if (Thread.interrupted()) {
                throw new AssertionError("waited in vain");
            }
            LockSupport.parkNanos(20_000);
        }
    }

    private HttpRequest.Builder request(String path) {
        return HttpRequest.newBuilder(URI.create("http://localhost:" + gateway.httpPort() + path));
    }

    private HttpRequest.Builder post(String body) {
        return request("/quotes").setHeader("Content-Type", "application/json").POST(BodyPublishers.ofString(body));
    }

    private HttpResponse<String> send(HttpRequest.Builder request) throws Exception {
        return client.send(request.build(), BodyHandlers.ofString());
    }

    private CompletableFuture<HttpResponse<String>> sendAsync(HttpRequest.Builder request) {
        return client.sendAsync(request.build(), BodyHandlers.ofString());
    }

    /** The answer's first line. Java's own client does not let us choose the host. */
    private String raw(String request) throws IOException {
        try (Socket socket = new Socket(InetAddress.getLoopbackAddress(), gateway.httpPort())) {
            socket.getOutputStream().write(request.getBytes(StandardCharsets.UTF_8));
            return new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8)).readLine();
        }
    }
}
