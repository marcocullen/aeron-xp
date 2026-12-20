package org.starquake.control;

import org.starquake.config.ClientRecord;

import java.util.Arrays;
import java.util.List;
import java.util.stream.IntStream;

/** Changes to clients for tests: as the page writes them, and as the store takes them. */
final class ClientRequests {
    static final String OVERLAY =
            "{\"enabled\":true,\"markupTicks\":3,\"skewTicks\":0,\"minSpreadTicks\":1,\"maxAmount\":25000000}";
    static final String CLIENT =
            "{\"maxRequestsPerSecond\":500,\"general\":" + OVERLAY + ",\"pairs\":{\"EURUSD\":" + OVERLAY + "}}";

    private ClientRequests() {
    }

    static String changes(String... clients) {
        return "{\"changes\":[" + String.join(",", clients) + "]}";
    }

    static String client(int id, long basedOnRevision, String client) {
        return "{\"id\":" + id + ",\"basedOnRevision\":" + basedOnRevision + ",\"client\":" + client + "}";
    }

    static String skewed(int id, long basedOnRevision, int skewTicks) {
        return client(id, basedOnRevision, CLIENT.replaceFirst("\"skewTicks\":0", "\"skewTicks\":" + skewTicks));
    }

    /** The client as it is now, but for the skew. */
    static ClientRecord withSkew(ClientStore store, int id, int skewTicks) {
        ClientRecord change = new ClientRecord();
        change.copyFrom(store.client(id));
        change.general.skewTicks = skewTicks;
        return change;
    }

    static List<ClientRecord> withSkew(ClientStore store, IntStream ids, int skewTicks) {
        return ids.mapToObj(id -> withSkew(store, id, skewTicks)).toList();
    }

    static long[] revisions(ClientStore store) {
        return Arrays.stream(store.clients()).mapToLong(client -> client.revision).toArray();
    }
}
