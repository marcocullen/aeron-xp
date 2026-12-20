package org.starquake.web;

import com.sun.net.httpserver.HttpHandler;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpResponse.BodyHandlers;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

@Timeout(20)
class SnapshotServerTest {
    @TempDir
    private Path files;

    private final LatestSnapshot snapshots = new LatestSnapshot();
    private final HttpClient client = HttpClient.newHttpClient();
    private SnapshotServer server;

    @BeforeEach
    void start() throws IOException {
        Files.writeString(files.resolve("index.html"), "<p>dashboard</p>");
        server = server(files, SnapshotServer.Access.ANY_PAGE, Map.of());
    }

    @AfterEach
    void stop() {
        client.shutdownNow();
        server.close();
    }

    @Test
    void servesTheLatestSnapshot() throws Exception {
        snapshots.publish("{\"a\":1}");
        snapshots.publish("{\"a\":2}");

        HttpResponse<String> response = get("/snapshot");

        assertEquals("{\"a\":2}", response.body());
        assertEquals("application/json", header(response, "Content-Type"));
        assertEquals("*", header(response, "Access-Control-Allow-Origin"));
    }

    @Test
    void streamsEachSnapshotAsAnEvent() throws Exception {
        snapshots.publish("{\"a\":1}");
        HttpResponse<InputStream> response =
                client.send(request("/events"), BodyHandlers.ofInputStream());
        BufferedReader body = new BufferedReader(new InputStreamReader(response.body(), StandardCharsets.UTF_8));

        assertEquals("text/event-stream", header(response, "Content-Type"));
        assertEquals("*", header(response, "Access-Control-Allow-Origin"));
        assertEquals("data: {\"a\":1}", body.readLine());
        assertEquals("", body.readLine());
        snapshots.publish("{\"a\":2}");
        assertEquals("data: {\"a\":2}", body.readLine());
    }

    @Test
    void aBrowserThatStopsReadingHoldsUpNobody() throws Exception {
        String large = "x".repeat(1024 * 1024);
        snapshots.publish("first");
        try (Socket stuck = new Socket()) {
            stuck.setReceiveBufferSize(4 * 1024);
            stuck.connect(new InetSocketAddress(InetAddress.getLoopbackAddress(), server.port()));
            stuck.getOutputStream().write("GET /events HTTP/1.1\r\nHost: x\r\n\r\n".getBytes(StandardCharsets.UTF_8));
            // It has its first event, and reads nothing after this.
            stuck.getInputStream().read();

            BufferedReader body = new BufferedReader(new InputStreamReader(
                    client.send(request("/events"), BodyHandlers.ofInputStream()).body(), StandardCharsets.UTF_8));
            assertEquals("data: first", body.readLine());
            body.readLine();
            for (int i = 0; i < 20; i++) {
                snapshots.publish(i + large);
                assertEquals("data: " + i + large, body.readLine());
                body.readLine();
            }
            assertEquals(200, get("/snapshot").statusCode());
        }
    }

    @Test
    void servesTheDashboardsFiles() throws Exception {
        HttpResponse<String> response = get("/");
        assertEquals("<p>dashboard</p>", response.body());
        assertEquals("*", header(response, "Access-Control-Allow-Origin"));
        assertEquals("no-cache", header(response, "Cache-Control"));
        assertEquals(404, get("/nothing.js").statusCode());
    }

    @Test
    void worksWithoutDashboardFiles() throws Exception {
        snapshots.publish("{}");
        try (SnapshotServer bare = server(files.resolve("missing"), SnapshotServer.Access.ANY_PAGE,
                Map.of())) {
            URI root = URI.create("http://localhost:" + bare.port());
            assertEquals(404, client.send(HttpRequest.newBuilder(root.resolve("/")).build(),
                    BodyHandlers.ofString()).statusCode());
            assertEquals("{}", client.send(HttpRequest.newBuilder(root.resolve("/snapshot")).build(),
                    BodyHandlers.ofString()).body());
        }
    }

    @Test
    void canKeepOtherSitesOutAndServeMore() throws Exception {
        try (SnapshotServer own = server(files, SnapshotServer.Access.OWN_PAGES,
                Map.of("/more", exchange -> SnapshotServer.reply(exchange, 201, "text/plain", "more")))) {
            HttpResponse<String> more = client.send(HttpRequest.newBuilder(
                    URI.create("http://localhost:" + own.port() + "/more")).build(), BodyHandlers.ofString());
            assertEquals(201, more.statusCode());
            assertEquals("more", more.body());
            assertEquals("", header(more, "Access-Control-Allow-Origin"));
        }
    }

    @Test
    void leadsTheRootToItsHomePage() throws Exception {
        try (SnapshotServer own = server(files, SnapshotServer.Access.OWN_PAGES, Map.of())) {
            assertTrue(raw(own, "GET / HTTP/1.1\r\nHost: localhost\r\n").startsWith("HTTP/1.1 302"));
            assertTrue(raw(own, "GET /index.html HTTP/1.1\r\nHost: localhost\r\n").startsWith("HTTP/1.1 200"));
        }
    }

    /** Java's own client does not let us set these headers, so this speaks HTTP by hand. */
    @Test
    void ownPagesMeansThisHostAndThisOrigin() throws Exception {
        snapshots.publish("{}");
        try (SnapshotServer own = server(files, SnapshotServer.Access.OWN_PAGES, Map.of())) {
            String request = "GET /snapshot HTTP/1.1\r\nHost: ";
            for (String allowed : List.of("localhost:8081", "127.0.0.1:1", "[::1]:8081",
                    "localhost:8081\r\nOrigin: http://localhost:8081")) {
                assertTrue(raw(own, request + allowed + "\r\n").startsWith("HTTP/1.1 200"), allowed);
            }
            for (String refused : List.of("evil.example", "localhost.evil.example:8081",
                    "localhost:8081\r\nOrigin: http://evil.example", "localhost:8081\r\nOrigin: null",
                    "localhost:8081\r\nOrigin: http://localhost:3000")) {
                assertTrue(raw(own, request + refused + "\r\n").startsWith("HTTP/1.1 403"), refused);
            }
        }
    }

    private static String raw(SnapshotServer to, String request) throws IOException {
        try (Socket socket = new Socket(InetAddress.getLoopbackAddress(), to.port())) {
            socket.getOutputStream().write((request + "Connection: close\r\n\r\n").getBytes(StandardCharsets.UTF_8));
            return new String(socket.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    private SnapshotServer server(Path staticDir, SnapshotServer.Access access, Map<String, HttpHandler> more)
            throws IOException {
        String home = access == SnapshotServer.Access.OWN_PAGES ? "/control/" : "/";
        return new SnapshotServer(new InetSocketAddress(0), staticDir, snapshots, home, access, more);
    }

    private HttpResponse<String> get(String path) throws Exception {
        return client.send(request(path), BodyHandlers.ofString());
    }

    private HttpRequest request(String path) {
        return HttpRequest.newBuilder(URI.create("http://localhost:" + server.port() + path)).build();
    }

    private static String header(HttpResponse<?> response, String name) {
        return response.headers().firstValue(name).orElse("");
    }
}
