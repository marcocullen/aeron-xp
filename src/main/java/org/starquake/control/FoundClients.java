package org.starquake.control;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.starquake.config.ClientRecord;
import org.starquake.config.Overlay;
import org.starquake.refdata.ClientTier;
import org.starquake.refdata.PairRegistry;

import java.io.UncheckedIOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * The answer to {@code GET /clients}, in the shape of {@code found} in {@code dashboard/sample-clients.json}.
 *
 * @param total   clients there are
 * @param matched clients that were meant, of which {@code clients} has the first
 */
record FoundClients(int total, int matched, List<Tier> tiers, Map<String, long[]> limits, List<Pair> pairs,
                    List<ClientValues> clients) {
    static final int MOST = 50;
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final List<Tier> TIERS = List.of(tier(ClientTier.PLATINUM), tier(ClientTier.GOLD),
            tier(ClientTier.SILVER), tier(ClientTier.BRONZE));
    private static final Map<String, long[]> LIMITS = allLimits();

    record Tier(int id, String label) {
    }

    record Pair(String symbol, long tickUnits) {
    }

    /** Those whose name contains the text, in any case, or whose id it is. Lowest id first. */
    static FoundClients byText(ClientRecord[] all, String text, PairRegistry pairs) {
        String wanted = text.strip().toLowerCase(Locale.ROOT);
        List<ClientRecord> first = new ArrayList<>();
        int matched = 0;
        for (ClientRecord client : all) {
            if (wanted.isEmpty() || wanted.equals(String.valueOf(client.clientId))
                    || client.name().toLowerCase(Locale.ROOT).contains(wanted)) {
                matched++;
                if (first.size() < MOST) {
                    first.add(client);
                }
            }
        }
        return of(all.length, matched, first, pairs);
    }

    /** @param clients at most {@link #MOST} */
    static FoundClients of(int total, int matched, List<ClientRecord> clients, PairRegistry registry) {
        List<Pair> pairs = new ArrayList<>();
        for (int pairId = 1; pairId <= registry.maxPairId(); pairId++) {
            pairs.add(new Pair(registry.symbol(pairId), registry.tickUnits(pairId)));
        }
        return new FoundClients(total, matched, TIERS, LIMITS, pairs,
                clients.stream().map(client -> ClientValues.of(client, registry)).toList());
    }

    String json() {
        try {
            return JSON.writeValueAsString(this);
        } catch (JsonProcessingException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static Tier tier(ClientTier tier) {
        return new Tier(tier.id, tier.label);
    }

    private static Map<String, long[]> allLimits() {
        Map<String, long[]> limits = new LinkedHashMap<>();
        limits.put("markupTicks", new long[]{Overlay.MIN_MARKUP_TICKS, Overlay.MAX_MARKUP_TICKS});
        limits.put("skewTicks", new long[]{-Overlay.MAX_SKEW_TICKS, Overlay.MAX_SKEW_TICKS});
        limits.put("minSpreadTicks", new long[]{Overlay.MIN_SPREAD_TICKS, Overlay.MAX_SPREAD_TICKS});
        limits.put("maxAmount", new long[]{1, ClientReader.MAX_AMOUNT});
        limits.put("maxRequestsPerSecond", new long[]{1, ClientRecord.MAX_REQUESTS_PER_SECOND});
        return limits;
    }
}
