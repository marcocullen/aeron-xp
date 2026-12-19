package org.starquake.control;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.starquake.config.TierConfig;
import org.starquake.refdata.ClientTier;
import org.starquake.refdata.PairRegistry;
import org.starquake.refdata.StandardBands;

import java.io.UncheckedIOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The message to the control panel: what is set, and what clients were last sent. Its shape is that of
 * {@code dashboard/sample-desk.json}, and the records below are that shape. Null is written as null, not left out.
 */
record DeskSnapshot(long time, long[] bandVolumes, List<Tier> tiers, Map<String, long[]> limits, List<Pair> pairs) {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final List<Tier> TIERS = clientTiers().stream().map(tier -> new Tier(tier.id, tier.label)).toList();
    private static final Map<String, long[]> LIMITS = allLimits();

    record Tier(int id, String label) {
    }

    record Pair(int id, String symbol, long tickUnits, Market market, List<Cell> tiers) {
    }

    record Market(long[][] quote, long ageMillis) {
    }

    record Cell(int tier, ConfigValues config, Long liveRevision, long[][] quote, Long ageMillis, double quotesPerSecond,
                double breakoutsPerSecond) {
    }

    /**
     * @param configs    by {@link ConfigStore#index}
     * @param live       the same
     * @param timeMillis the time of day, for people
     * @param now        on the clock that the quotes' arrivals were timed with
     */
    static String json(PairRegistry registry, TierConfig[] configs, LiveCell[] live, long timeMillis, long now) {
        List<Pair> pairs = new ArrayList<>();
        for (int pairId = 1; pairId <= registry.maxPairId(); pairId++) {
            List<Cell> cells = new ArrayList<>();
            for (ClientTier tier : clientTiers()) {
                int index = ConfigStore.index(pairId, tier.id);
                LiveCell cell = live[index];
                cells.add(new Cell(tier.id, ConfigValues.of(configs[index]), cell.revision(), cell.prices(),
                        cell.ageMillis(now), cell.quotesPerSecond(now), cell.breakoutsPerSecond(now)));
            }
            LiveCell house = live[ConfigStore.index(pairId, ClientTier.HOUSE.id)];
            Market market = house.heard() ? new Market(house.prices(), house.ageMillis(now)) : null;
            pairs.add(new Pair(pairId, registry.symbol(pairId), registry.tickUnits(pairId), market, cells));
        }
        try {
            return JSON.writeValueAsString(
                    new DeskSnapshot(timeMillis, StandardBands.volumes(), TIERS, LIMITS, pairs));
        } catch (JsonProcessingException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static List<ClientTier> clientTiers() {
        return List.of(ClientTier.PLATINUM, ClientTier.GOLD, ClientTier.SILVER, ClientTier.BRONZE);
    }

    private static Map<String, long[]> allLimits() {
        Map<String, long[]> limits = new LinkedHashMap<>();
        limits.put("markupTicks", new long[]{0, TierConfig.MAX_MARKUP_TICKS});
        limits.put("minSpreadTicks", new long[]{0, TierConfig.MAX_SPREAD_TICKS});
        limits.put("maxSpreadTicks", new long[]{1, TierConfig.MAX_SPREAD_TICKS});
        limits.put("skewTicks", new long[]{-TierConfig.MAX_SKEW_TICKS, TierConfig.MAX_SKEW_TICKS});
        limits.put("intervalMicros", new long[]{0, TierConfig.MAX_INTERVAL_MICROS});
        limits.put("breakoutMilliBps", new long[]{0, TierConfig.MAX_BREAKOUT_MILLI_BPS});
        limits.put("breakoutFloorMicros", new long[]{0, TierConfig.MAX_INTERVAL_MICROS});
        limits.put("maxVolume", new long[]{StandardBands.volume(0), TierConfig.MAX_VOLUME});
        return limits;
    }
}
