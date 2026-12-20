package org.starquake.control;

import com.sun.net.httpserver.HttpExchange;

import java.io.IOException;

/** What every {@code POST} of JSON has in common: one address, one method, one type, and a limit to its size. */
final class JsonPost {
    static final int MAX_BODY_BYTES = 1024 * 1024;

    /** Answers with what is wrong, in the form of that address. */
    interface Refusal {
        void refuse(HttpExchange exchange, int status, String text) throws IOException;
    }

    private JsonPost() {
    }

    /** @return the body, or null if the request has been refused */
    static byte[] read(HttpExchange exchange, String path, Refusal refusal) throws IOException {
        if (!exchange.getRequestURI().getPath().equals(path)) {
            refusal.refuse(exchange, 404, "No such address");
            return null;
        }
        if (!exchange.getRequestMethod().equals("POST")) {
            exchange.getResponseHeaders().set("Allow", "POST");
            refusal.refuse(exchange, 405, "Only POST");
            return null;
        }
        String type = exchange.getRequestHeaders().getFirst("Content-Type");
        if (type == null || !type.split(";", 2)[0].trim().equalsIgnoreCase("application/json")) {
            refusal.refuse(exchange, 415, "Content-Type must be application/json");
            return null;
        }
        byte[] body = exchange.getRequestBody().readNBytes(MAX_BODY_BYTES + 1);
        if (body.length > MAX_BODY_BYTES) {
            refusal.refuse(exchange, 413, "At most " + MAX_BODY_BYTES + " bytes");
            return null;
        }
        return body;
    }
}
