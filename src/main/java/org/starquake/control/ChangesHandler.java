package org.starquake.control;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import org.starquake.config.TierConfig;
import org.starquake.json.JsonPost;
import org.starquake.refdata.PairRegistry;
import org.starquake.web.SnapshotServer;

import java.io.IOException;
import java.util.List;
import java.util.Map;

/**
 * {@code POST /changes}, as described in docs/CONTROL.md. Each request has a thread of its own. The server has already
 * turned away those that do not come from our own page.
 */
final class ChangesHandler implements HttpHandler {
    private static final ObjectMapper JSON = new ObjectMapper();

    private final ConfigStore store;
    private final PairRegistry pairs;

    ChangesHandler(ConfigStore store, PairRegistry pairs) {
        this.store = store;
        this.pairs = pairs;
    }

    @Override
    public void handle(HttpExchange exchange) throws IOException {
        byte[] body = JsonPost.read(exchange, "/changes", ChangesHandler::refuse);
        if (body == null) {
            return;
        }
        CellReader reader = new CellReader(pairs, "changes", "basedOnRevision");
        List<TierConfig> changes = reader.read(body);
        if (!reader.problems().isEmpty()) {
            answer(exchange, 400, Map.of("problems", reader.problems()));
            return;
        }
        ConfigStore.Outcome outcome;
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
        answer(exchange, status, Map.of("problems", List.of(new Problem(null, null, null, text))));
    }

    private static void answer(HttpExchange exchange, int status, Object body) throws IOException {
        SnapshotServer.reply(exchange, status, "application/json", JSON.writeValueAsString(body));
    }
}
