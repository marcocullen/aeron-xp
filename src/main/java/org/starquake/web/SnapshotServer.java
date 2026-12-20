package org.starquake.web;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import com.sun.net.httpserver.HttpServer;
import com.sun.net.httpserver.SimpleFileServer;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Serves the snapshots of one service to browsers, at {@code /snapshot} and as events at {@code /events}, with the files of
 * its pages. Each request has a virtual thread of its own, so a
 * browser that stops reading blocks nothing but that thread.
 */
public final class SnapshotServer implements AutoCloseable {
    /** Who may use what we serve. */
    public enum Access {
        /** Any page, whoever served it, may read. */
        ANY_PAGE,
        /**
         * Only our own pages, on this machine. A request must name this machine as its host, or a site whose name suddenly
         * points here could read everything. One that comes from a page must come from ours.
         */
        OWN_PAGES
    }

    private static final Set<String> OWN_HOSTS = Set.of("localhost", "127.0.0.1", "[::1]");

    private final LatestSnapshot snapshots;
    private final Access access;
    private final ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();
    private final HttpServer server;

    /**
     * @param address   port 0 for any free one
     * @param staticDir need not exist, in which case only the data is served
     * @param snapshots null for a service that has none, and then there is no {@code /snapshot} and no {@code /events}
     * @param home      where {@code /} leads, or {@code /} itself for the files' own index
     * @param access    who may read it
     * @param more      further handlers by path. They win over a file of the same name
     */
    public SnapshotServer(InetSocketAddress address, Path staticDir, LatestSnapshot snapshots, String home,
                          Access access, Map<String, HttpHandler> more) throws IOException {
        this.snapshots = snapshots;
        this.access = access;
        server = HttpServer.create(address, 0);
        server.setExecutor(executor);
        if (snapshots != null) {
            serve("/events", events(snapshots));
            serve("/snapshot", this::snapshot);
        }
        HttpHandler files = Files.isDirectory(staticDir)
                ? SimpleFileServer.createFileHandler(staticDir.toAbsolutePath().normalize())
                : exchange -> reply(exchange, 404, "text/plain", "No dashboard files in " + staticDir + "\n");
        serve("/", exchange -> {
            if (!home.equals("/") && exchange.getRequestURI().getPath().equals("/")) {
                exchange.getResponseHeaders().set("Location", home);
                reply(exchange, 302, "text/plain", "");
            } else {
                // Ask each time, or after an update a page could run on modules of two versions.
                exchange.getResponseHeaders().set("Cache-Control", "no-cache");
                files.handle(exchange);
            }
        });
        more.forEach(this::serve);
        server.start();
    }

    public int port() {
        return server.getAddress().getPort();
    }

    private void serve(String path, HttpHandler handler) {
        server.createContext(path, access == Access.OWN_PAGES ? onlyForOwnPages(handler) : exchange -> {
            exchange.getResponseHeaders().set("Access-Control-Allow-Origin", "*");
            handler.handle(exchange);
        });
    }

    private static HttpHandler onlyForOwnPages(HttpHandler handler) {
        return exchange -> {
            String host = exchange.getRequestHeaders().getFirst("Host");
            String origin = exchange.getRequestHeaders().getFirst("Origin");
            boolean ours = host != null && OWN_HOSTS.contains(host.replaceFirst(":\\d+$", ""))
                    && (origin == null || origin.equals("http://" + host));
            if (ours) {
                handler.handle(exchange);
            } else {
                reply(exchange, 403, "application/json", "{\"problems\":[{\"pair\":null,\"tier\":null,\"field\":null,"
                        + "\"text\":\"Only this service's own pages may ask\"}]}");
            }
        };
    }

    private void snapshot(HttpExchange exchange) throws IOException {
        try {
            reply(exchange, 200, "application/json", snapshots.awaitAfter(0).json());
        } catch (InterruptedException e) {
            // We are shutting down.
            exchange.close();
        }
    }

    /** Every snapshot from now on, as server-sent events. For one more stream of them beside {@code /events}. */
    public static HttpHandler events(LatestSnapshot snapshots) {
        return exchange -> {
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
        };
    }

    /**
     * One value of the query, or null if it is not there. The URI has been parsed by now, so what is in it can be
     * decoded.
     */
    public static String parameter(HttpExchange exchange, String name) {
        String query = exchange.getRequestURI().getRawQuery();
        for (String each : query == null ? new String[0] : query.split("&")) {
            String[] parts = each.split("=", 2);
            if (parts.length == 2 && parts[0].equals(name)) {
                return URLDecoder.decode(parts[1], StandardCharsets.UTF_8);
            }
        }
        return null;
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
