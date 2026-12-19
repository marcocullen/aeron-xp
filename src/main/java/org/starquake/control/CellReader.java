package org.starquake.control;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.StreamReadFeature;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.json.JsonMapper;
import org.starquake.config.ConfigProblem;
import org.starquake.config.TierConfig;
import org.starquake.refdata.ClientTier;
import org.starquake.refdata.PairRegistry;

import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Reads a list of cells, from a request or from the saved file, which have the same form. It takes nothing for granted
 * and converts nothing: a 1.5 for a whole number, or a misspelt field, is a mistake to report and not to guess at.
 * House is refused, because nobody can edit it. Use a new one for each text.
 */
final class CellReader {
    private static final ObjectMapper JSON = JsonMapper.builder()
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .build();
    private static final List<String> CONFIG_FIELDS = List.of("enabled", "markupTicks", "minSpreadTicks",
            "maxSpreadTicks", "skewTicks", "intervalMicros", "breakoutMilliBps", "breakoutFloorMicros", "maxVolume");
    /**
     * A problem repeats text from the request. Without these two limits a small request could ask for an answer that
     * fills the memory.
     */
    static final int MAX_PROBLEMS = 200;
    static final int MAX_TEXT_LENGTH = 200;
    private static final String NOT_WHOLE = "Must be a whole number, and not a huge one";

    private final PairRegistry pairs;
    private final String listField;
    private final String revisionField;
    private final Map<String, Integer> pairIds = new HashMap<>();
    private final List<Problem> problems = new ArrayList<>();
    /** Also those that are not in the list any more. */
    private int problemCount;

    /**
     * @param listField     the name of the list
     * @param revisionField the name of the revision that each cell comes with
     */
    CellReader(PairRegistry pairs, String listField, String revisionField) {
        this.pairs = pairs;
        this.listField = listField;
        this.revisionField = revisionField;
        for (int pairId = 1; pairId <= pairs.maxPairId(); pairId++) {
            pairIds.put(pairs.symbol(pairId), pairId);
        }
    }

    /** What was wrong, up to {@link #MAX_PROBLEMS}. If there is anything, do not use what {@link #read} returned. */
    List<Problem> problems() {
        return problems;
    }

    /** @return one for each cell, with the revision that came with it */
    List<TierConfig> read(byte[] json) {
        List<TierConfig> cells = new ArrayList<>();
        JsonNode root;
        try {
            root = JSON.readTree(json);
        } catch (IOException e) {
            String reason = e instanceof JsonProcessingException notJson
                    ? notJson.getOriginalMessage() : e.getMessage();
            report(null, null, null, "Not valid JSON: " + reason);
            return cells;
        }
        if (!hasExactly(root, List.of(listField), null, null)) {
            return cells;
        }
        JsonNode list = root.get(listField);
        int most = pairs.maxPairId() * (ClientTier.COUNT - 1);
        if (!list.isArray() || list.isEmpty() || list.size() > most) {
            report(null, null, listField, "Must be a list of 1 to " + most);
            return cells;
        }
        Set<Integer> seen = new HashSet<>();
        for (JsonNode node : list) {
            if (problemCount >= MAX_PROBLEMS) {
                break;
            }
            TierConfig cell = cell(node);
            if (cell != null && !seen.add(ConfigStore.index(cell.pairId, cell.tierId))) {
                report(pairs.symbol(cell.pairId), cell.tierId, null, "More than once in the list");
            }
            cells.add(cell);
        }
        return cells;
    }

    /** @return null if there is something wrong with it */
    private TierConfig cell(JsonNode node) {
        int problemsBefore = problemCount;
        String pair = node.path("pair").textValue();
        JsonNode tierNode = node.path("tier");
        Integer tier = isInt(tierNode) ? tierNode.intValue() : null;
        if (!hasExactly(node, List.of("pair", "tier", revisionField, "config"), pair, tier)) {
            return null;
        }
        if (!pairIds.containsKey(pair)) {
            report(pair, tier, "pair", "No such pair");
        }
        if (tier == null || !ClientTier.isKnown(tier) || tier == ClientTier.HOUSE.id) {
            report(pair, tier, "tier", "Must be 1 to " + (ClientTier.COUNT - 1));
        }
        TierConfig config = new TierConfig();
        config.revision = wholeLong(node, revisionField, pair, tier);
        JsonNode values = node.get("config");
        if (hasExactly(values, CONFIG_FIELDS, pair, tier)) {
            readValues(values, config, pair, tier);
        }
        if (problemCount > problemsBefore) {
            return null;
        }
        config.pairId = pairIds.get(pair);
        config.tierId = tier;
        ConfigProblem problem = config.check();
        if (problem != ConfigProblem.NONE) {
            report(pair, tier, problem.field, problem.text);
            return null;
        }
        return config;
    }

    private void readValues(JsonNode values, TierConfig into, String pair, Integer tier) {
        JsonNode enabled = values.get("enabled");
        if (!enabled.isBoolean()) {
            report(pair, tier, "enabled", "Must be true or false");
        }
        into.enabled = enabled.booleanValue();
        JsonNode markup = values.get("markupTicks");
        if (markup.isArray() && markup.size() == into.markupTicks.length && allInts(markup)) {
            for (int band = 0; band < into.markupTicks.length; band++) {
                into.markupTicks[band] = markup.get(band).intValue();
            }
        } else {
            report(pair, tier, "markupTicks",
                    "Must be a list of " + into.markupTicks.length + " whole numbers, one for each size");
        }
        into.minSpreadTicks = wholeInt(values, "minSpreadTicks", pair, tier);
        into.maxSpreadTicks = wholeInt(values, "maxSpreadTicks", pair, tier);
        into.skewTicks = wholeInt(values, "skewTicks", pair, tier);
        into.intervalMicros = wholeInt(values, "intervalMicros", pair, tier);
        into.breakoutMilliBps = wholeInt(values, "breakoutMilliBps", pair, tier);
        into.breakoutFloorMicros = wholeInt(values, "breakoutFloorMicros", pair, tier);
        into.maxVolume = wholeLong(values, "maxVolume", pair, tier);
    }

    private boolean hasExactly(JsonNode node, List<String> fields, String pair, Integer tier) {
        if (!node.isObject()) {
            report(pair, tier, null, "Must be an object with " + String.join(", ", fields));
            return false;
        }
        int problemsBefore = problemCount;
        for (String field : fields) {
            if (!node.has(field)) {
                report(pair, tier, field, "Missing");
            }
        }
        node.fieldNames().forEachRemaining(field -> {
            if (!fields.contains(field)) {
                report(pair, tier, field, "Unknown field");
            }
        });
        return problemCount == problemsBefore;
    }

    private int wholeInt(JsonNode node, String field, String pair, Integer tier) {
        JsonNode value = node.get(field);
        if (!isInt(value)) {
            report(pair, tier, field, NOT_WHOLE);
        }
        return value.intValue();
    }

    private long wholeLong(JsonNode node, String field, String pair, Integer tier) {
        JsonNode value = node.get(field);
        if (!value.isIntegralNumber() || !value.canConvertToLong()) {
            report(pair, tier, field, NOT_WHOLE);
        }
        return value.longValue();
    }

    private void report(String pair, Integer tier, String field, String text) {
        problemCount++;
        if (problems.size() < MAX_PROBLEMS) {
            problems.add(new Problem(shortened(pair), tier, shortened(field), shortened(text)));
        }
    }

    private static String shortened(String text) {
        return text == null || text.length() <= MAX_TEXT_LENGTH ? text : text.substring(0, MAX_TEXT_LENGTH) + "...";
    }

    private static boolean allInts(JsonNode list) {
        for (JsonNode value : list) {
            if (!isInt(value)) {
                return false;
            }
        }
        return true;
    }

    private static boolean isInt(JsonNode value) {
        return value.isIntegralNumber() && value.canConvertToInt();
    }
}
