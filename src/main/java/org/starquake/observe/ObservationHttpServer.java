package org.starquake.observe;

import com.sun.net.httpserver.Filter;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import com.sun.net.httpserver.HttpServer;
import com.sun.net.httpserver.SimpleFileServer;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Serves the snapshots to browsers, and the dashboard's own files. Each request has a virtual thread of its own, so a
 * browser that stops reading blocks nothing but that thread.
 */
final class ObservationHttpServer implements AutoCloseable {
    private final LatestSnapshot snapshots;
    private final ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();
    private final HttpServer server;

    /**
     * @param port      0 for any free one
     * @param staticDir need not exist, in which case only the data is served
     */
    ObservationHttpServer(int port, Path staticDir, LatestSnapshot snapshots) throws IOException {
        this.snapshots = snapshots;
        server = HttpServer.create(new InetSocketAddress(port), 0);
        server.setExecutor(executor);
        serve("/events", this::events);
        serve("/snapshot", this::snapshot);
        serve("/", Files.isDirectory(staticDir)
                ? SimpleFileServer.createFileHandler(staticDir.toAbsolutePath().normalize())
                : exchange -> reply(exchange, 404, "text/plain", "No dashboard files in " + staticDir + "\n"));
        server.start();
    }

    int port() {
        return server.getAddress().getPort();
    }

    private void serve(String path, HttpHandler handler) {
        server.createContext(path, handler).getFilters().add(Filter.beforeHandler("lets any page read this",
                exchange -> exchange.getResponseHeaders().set("Access-Control-Allow-Origin", "*")));
    }

    private void snapshot(HttpExchange exchange) throws IOException {
        try {
            reply(exchange, 200, "application/json", snapshots.awaitAfter(0).json());
        } catch (InterruptedException e) {
            // We are shutting down.
            exchange.close();
        }
    }

    private void events(HttpExchange exchange) throws IOException {
        exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
        exchange.getResponseHeaders().set("Cache-Control", "no-cache");
        try (exchange) {
            // Length 0 means "not known yet".
            exchange.sendResponseHeaders(200, 0);
            OutputStream body = exchange.getResponseBody();
            long seen = 0;
            while (true) {
                LatestSnapshot.Snapshot next = snapshots.awaitAfter(seen);
                body.write(("data: " + next.json() + "\n\n").getBytes(StandardCharsets.UTF_8));
                body.flush();
                seen = next.number();
            }
        } catch (IOException | InterruptedException e) {
            // The browser has gone, or we are shutting down. Either way this stream is over.
        }
    }

    private static void reply(HttpExchange exchange, int status, String type, String text) throws IOException {
        try (exchange) {
            byte[] body = text.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", type);
            exchange.getResponseHeaders().set("Cache-Control", "no-cache");
            exchange.sendResponseHeaders(status, body.length);
            exchange.getResponseBody().write(body);
        }
    }

    @Override
    public void close() {
        server.stop(0);
        executor.shutdownNow();
    }
}
