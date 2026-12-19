package org.starquake.web;

import com.sun.net.httpserver.Filter;
import com.sun.net.httpserver.HttpContext;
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
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Serves the snapshots of one service to browsers, at {@code /snapshot} and as events at {@code /events}, with the files of
 * its pages. Each request has a virtual thread of its own, so a
 * browser that stops reading blocks nothing but that thread.
 */
public final class SnapshotServer implements AutoCloseable {
    /** Whether a page that another site served may read what we serve. */
    public enum Access { ANY_PAGE, OWN_PAGES }

    private final LatestSnapshot snapshots;
    private final Access access;
    private final ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();
    private final HttpServer server;

    /**
     * @param address   port 0 for any free one
     * @param staticDir need not exist, in which case only the data is served
     * @param access    who may read it
     * @param more      further handlers by path. They win over a file of the same name
     */
    public SnapshotServer(InetSocketAddress address, Path staticDir, LatestSnapshot snapshots, Access access,
                          Map<String, HttpHandler> more) throws IOException {
        this.snapshots = snapshots;
        this.access = access;
        server = HttpServer.create(address, 0);
        server.setExecutor(executor);
        serve("/events", this::events);
        serve("/snapshot", this::snapshot);
        serve("/", Files.isDirectory(staticDir)
                ? SimpleFileServer.createFileHandler(staticDir.toAbsolutePath().normalize())
                : exchange -> reply(exchange, 404, "text/plain", "No dashboard files in " + staticDir + "\n"));
        more.forEach(this::serve);
        server.start();
    }

    public int port() {
        return server.getAddress().getPort();
    }

    private void serve(String path, HttpHandler handler) {
        HttpContext context = server.createContext(path, handler);
        if (access == Access.ANY_PAGE) {
            context.getFilters().add(Filter.beforeHandler("lets any page read this",
                    exchange -> exchange.getResponseHeaders().set("Access-Control-Allow-Origin", "*")));
        }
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

    /** Answers and closes the exchange. */
    public static void reply(HttpExchange exchange, int status, String type, String text) throws IOException {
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
