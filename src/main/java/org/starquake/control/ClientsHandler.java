package org.starquake.control;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import org.starquake.config.ClientRecord;
import org.starquake.refdata.PairRegistry;
import org.starquake.web.SnapshotServer;

import java.io.IOException;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.stream.Stream;

/**
 * {@code GET /clients} and {@code POST /clients/changes}, as described in docs/RFQ.md. Each request has a thread of its
 * own. The server has already turned away those that do not come from our own page.
 */
final class ClientsHandler {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String IDS_WANTED = "Must be 1 to " + FoundClients.MOST + " ids, with commas between them";

    private final ClientStore store;
    private final PairRegistry pairs;

    ClientsHandler(ClientStore store, PairRegistry pairs) {
        this.store = store;
        this.pairs = pairs;
    }

    void find(HttpExchange exchange) throws IOException {
        if (!exchange.getRequestURI().getPath().equals("/clients")) {
            refuse(exchange, 404, "No such address");
            return;
        }
        if (!exchange.getRequestMethod().equals("GET")) {
            exchange.getResponseHeaders().set("Allow", "GET");
            refuse(exchange, 405, "Only GET");
            return;
        }
        String ids = parameter(exchange, "ids");
        if (ids == null) {
            String text = Objects.requireNonNullElse(parameter(exchange, "find"), "");
            reply(exchange, 200, FoundClients.byText(store.clients(), text, pairs).json());
            return;
        }
        if (!ids.matches("\\d{1,9}(,\\d{1,9}){0," + (FoundClients.MOST - 1) + "}")) {
            answer(exchange, 400, Map.of("problems", List.of(new ClientProblem(null, null, "ids", IDS_WANTED))));
            return;
        }
        List<ClientRecord> clients = Stream.of(ids.split(",")).map(Integer::valueOf).distinct().sorted()
                .map(store::client).filter(Objects::nonNull).toList();
        reply(exchange, 200, FoundClients.of(store.clients().length, clients.size(), clients, pairs).json());
    }

    /** Null if it is not there. The URI has been parsed by now, so what is in it can be decoded. */
    private static String parameter(HttpExchange exchange, String name) {
        String query = exchange.getRequestURI().getRawQuery();
        for (String each : query == null ? new String[0] : query.split("&")) {
            String[] parts = each.split("=", 2);
            if (parts.length == 2 && parts[0].equals(name)) {
                return URLDecoder.decode(parts[1], StandardCharsets.UTF_8);
            }
        }
        return null;
    }

    void change(HttpExchange exchange) throws IOException {
        byte[] body = JsonPost.read(exchange, "/clients/changes", ClientsHandler::refuse);
        if (body == null) {
            return;
        }
        ClientReader reader = new ClientReader(pairs);
        List<ClientRecord> changes = reader.changes(body, store::client);
        if (!reader.problems().isEmpty()) {
            answer(exchange, 400, Map.of("problems", reader.problems()));
            return;
        }
        ClientStore.Outcome outcome;
        try {
            outcome = store.change(changes);
        } catch (IOException e) {
            e.printStackTrace();
            refuse(exchange, 500, "Nothing was changed, because it could not be saved");
            return;
        }
        if (outcome.conflicts().isEmpty()) {
            answer(exchange, 200, Map.of("revision", outcome.revision()));
        } else {
            answer(exchange, 409, Map.of("conflicts", outcome.conflicts()));
        }
    }

    private static void refuse(HttpExchange exchange, int status, String text) throws IOException {
        answer(exchange, status, Map.of("problems", List.of(new ClientProblem(null, null, null, text))));
    }

    private static void answer(HttpExchange exchange, int status, Object body) throws IOException {
        reply(exchange, status, JSON.writeValueAsString(body));
    }

    private static void reply(HttpExchange exchange, int status, String json) throws IOException {
        SnapshotServer.reply(exchange, status, "application/json", json);
    }
}
