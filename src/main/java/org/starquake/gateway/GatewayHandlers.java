package org.starquake.gateway;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import org.starquake.json.JsonPost;
import org.starquake.refdata.PairRegistry;
import org.starquake.rfq.RfqRequest;
import org.starquake.web.SnapshotServer;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * {@code GET /clients} and {@code POST /quotes}, as described in docs/RFQ.md. Each request has a thread of its own. The
 * server has already turned away those that do not come from our own page.
 */
final class GatewayHandlers {
    /** A request takes some 200. */
    static final int MAX_BODY_BYTES = 4 * 1024;
    private static final ObjectMapper JSON = new ObjectMapper();

    /** In the shape of {@code noAnswer} in {@code dashboard/sample-rfq.json}. */
    record NoAnswer(String status, int attempts, long gatewayNanos) {
    }

    private final GatewayAgent agent;
    private final ClientNames names;
    private final RequestReader reader;

    GatewayHandlers(GatewayAgent agent, ClientNames names, PairRegistry pairs) {
        this.agent = agent;
        this.names = names;
        reader = new RequestReader(pairs);
    }

    void clients(HttpExchange exchange) throws IOException {
        if (!exchange.getRequestURI().getPath().equals("/clients")) {
            refuse(exchange, 404, "No such address");
        } else if (!exchange.getRequestMethod().equals("GET")) {
            exchange.getResponseHeaders().set("Allow", "GET");
            refuse(exchange, 405, "Only GET");
        } else {
            reply(exchange, 200, names.find(Objects.requireNonNullElse(SnapshotServer.parameter(exchange, "find"), "")));
        }
    }

    void quotes(HttpExchange exchange) throws IOException {
        long start = System.nanoTime();
        byte[] body = JsonPost.read(exchange, "/quotes", MAX_BODY_BYTES, GatewayHandlers::refuse);
        if (body == null) {
            return;
        }
        RfqRequest request = new RfqRequest();
        List<Problem> problems = new ArrayList<>();
        reader.read(body, request, problems);
        if (!problems.isEmpty()) {
            reply(exchange, 400, Map.of("problems", problems));
            return;
        }
        Outcome outcome;
        try {
            outcome = agent.ask(request);
        } catch (InterruptedException e) {
            // The server is closing, and with it every thread of HTTP.
            outcome = GatewayAgent.STOPPING;
        }
        long gatewayNanos = System.nanoTime() - start;
        switch (outcome) {
            case Outcome.Answered(QuoteAnswer answer) -> reply(exchange, 200, answer.withGatewayNanos(gatewayNanos));
            case Outcome.NoAnswer(int attempts) ->
                    reply(exchange, 504, new NoAnswer("NO_ANSWER", attempts, gatewayNanos));
            case Outcome.Refused(int status, String text) -> refuse(exchange, status, text);
        }
    }

    private static void refuse(HttpExchange exchange, int status, String text) throws IOException {
        reply(exchange, status, Map.of("problems", List.of(new Problem(null, text))));
    }

    private static void reply(HttpExchange exchange, int status, Object body) throws IOException {
        SnapshotServer.reply(exchange, status, "application/json", JSON.writeValueAsString(body));
    }
}
