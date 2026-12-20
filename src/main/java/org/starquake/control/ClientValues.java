package org.starquake.control;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonPropertyOrder;
import org.starquake.config.ClientRecord;
import org.starquake.config.Overlay;
import org.starquake.refdata.PairRegistry;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * A {@link ClientRecord} as JSON, with the fields in the order of {@code dashboard/sample-clients.json}. What is null
 * is left out: who the client is and the revision, where they are written next to these values and not among them.
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
@JsonPropertyOrder({"id", "name", "tier", "revision", "maxRequestsPerSecond", "general", "pairs"})
record ClientValues(Integer id, String name, Integer tier, Long revision, int maxRequestsPerSecond, Values general,
                    Map<String, Values> pairs) {
    /** An {@link Overlay}. */
    record Values(boolean enabled, int markupTicks, int skewTicks, int minSpreadTicks, long maxAmount) {
        static Values of(Overlay overlay) {
            return new Values(overlay.enabled, overlay.markupTicks, overlay.skewTicks, overlay.minSpreadTicks,
                    overlay.maxAmount);
        }
    }

    /** All there is to know about it. */
    static ClientValues of(ClientRecord client, PairRegistry pairs) {
        return new ClientValues(client.clientId, client.name(), client.tierId, client.revision,
                client.maxRequestsPerSecond, Values.of(client.general), own(client, pairs));
    }

    /** What the desk has set, with its revision. */
    static ClientValues set(ClientRecord client, PairRegistry pairs) {
        return new ClientValues(null, null, null, client.revision, client.maxRequestsPerSecond,
                Values.of(client.general), own(client, pairs));
    }

    /** Only what the desk has set. */
    static ClientValues withoutRevision(ClientRecord client, PairRegistry pairs) {
        return new ClientValues(null, null, null, null, client.maxRequestsPerSecond, Values.of(client.general),
                own(client, pairs));
    }

    private static Map<String, Values> own(ClientRecord client, PairRegistry pairs) {
        Map<String, Values> own = new LinkedHashMap<>();
        for (int pairId = 1; pairId <= pairs.maxPairId(); pairId++) {
            if (client.hasOwn(pairId)) {
                own.put(pairs.symbol(pairId), Values.of(client.overlay(pairId)));
            }
        }
        return own;
    }
}
