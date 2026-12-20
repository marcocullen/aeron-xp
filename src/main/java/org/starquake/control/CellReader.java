package org.starquake.control;

import com.fasterxml.jackson.databind.JsonNode;
import org.starquake.config.ConfigProblem;
import org.starquake.config.TierConfig;
import org.starquake.json.StrictJson;
import org.starquake.refdata.ClientTier;
import org.starquake.refdata.PairRegistry;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Reads a list of cells, from a request or from the saved file, which have the same form, as {@link StrictJson} does.
 * House is refused, because nobody can edit it. Use a new one for each text.
 */
final class CellReader {
    private static final List<String> CONFIG_FIELDS = List.of("enabled", "markupTicks", "minSpreadTicks",
            "maxSpreadTicks", "skewTicks", "intervalMicros", "breakoutMilliBps", "breakoutFloorMicros", "maxVolume");

    private final PairRegistry pairs;
    private final String listField;
    private final String revisionField;
    private final Map<String, Integer> pairIds = new HashMap<>();
    private final StrictJson<Problem> json = new StrictJson<>();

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

    /** If there is anything here, do not use what {@link #read} returned. */
    List<Problem> problems() {
        return json.problems();
    }

    /** @return one for each cell, with the revision that came with it */
    List<TierConfig> read(byte[] text) {
        List<TierConfig> cells = new ArrayList<>();
        StrictJson.Place<Problem> whole = place(null, null);
        JsonNode root = json.parse(text, whole);
        if (root == null || !json.hasExactly(root, List.of(listField), whole)
                || !json.isList(root.get(listField), pairs.maxPairId() * (ClientTier.COUNT - 1), listField, whole)) {
            return cells;
        }
        Set<Integer> seen = new HashSet<>();
        for (JsonNode node : root.get(listField)) {
            if (json.isFull()) {
                break;
            }
            TierConfig cell = cell(node);
            if (cell != null && !seen.add(ConfigStore.index(cell.pairId, cell.tierId))) {
                json.report(place(pairs.symbol(cell.pairId), cell.tierId), null, "More than once in the list");
            }
            cells.add(cell);
        }
        return cells;
    }

    private static StrictJson.Place<Problem> place(String pair, Integer tier) {
        return (field, text) -> new Problem(StrictJson.shortened(pair), tier, field, text);
    }

    /** @return null if there is something wrong with it */
    private TierConfig cell(JsonNode node) {
        int problemsBefore = json.problemCount();
        String pair = node.path("pair").textValue();
        JsonNode tierNode = node.path("tier");
        Integer tier = StrictJson.isInt(tierNode) ? tierNode.intValue() : null;
        StrictJson.Place<Problem> place = place(pair, tier);
        if (!json.hasExactly(node, List.of("pair", "tier", revisionField, "config"), place)) {
            return null;
        }
        if (!pairIds.containsKey(pair)) {
            json.report(place, "pair", "No such pair");
        }
        if (tier == null || !ClientTier.isKnown(tier) || tier == ClientTier.HOUSE.id) {
            json.report(place, "tier", "Must be 1 to " + (ClientTier.COUNT - 1));
        }
        TierConfig config = new TierConfig();
        config.revision = json.wholeLong(node, revisionField, place);
        JsonNode values = node.get("config");
        if (json.hasExactly(values, CONFIG_FIELDS, place)) {
            readValues(values, config, place);
        }
        if (json.problemCount() > problemsBefore) {
            return null;
        }
        config.pairId = pairIds.get(pair);
        config.tierId = tier;
        ConfigProblem problem = config.check();
        if (problem != ConfigProblem.NONE) {
            json.report(place, problem.field, problem.text);
            return null;
        }
        return config;
    }

    private void readValues(JsonNode values, TierConfig into, StrictJson.Place<Problem> place) {
        into.enabled = json.yesOrNo(values, "enabled", place);
        JsonNode markup = values.get("markupTicks");
        if (markup.isArray() && markup.size() == into.markupTicks.length && allInts(markup)) {
            for (int band = 0; band < into.markupTicks.length; band++) {
                into.markupTicks[band] = markup.get(band).intValue();
            }
        } else {
            json.report(place, "markupTicks",
                    "Must be a list of " + into.markupTicks.length + " whole numbers, one for each size");
        }
        into.minSpreadTicks = json.wholeInt(values, "minSpreadTicks", place);
        into.maxSpreadTicks = json.wholeInt(values, "maxSpreadTicks", place);
        into.skewTicks = json.wholeInt(values, "skewTicks", place);
        into.intervalMicros = json.wholeInt(values, "intervalMicros", place);
        into.breakoutMilliBps = json.wholeInt(values, "breakoutMilliBps", place);
        into.breakoutFloorMicros = json.wholeInt(values, "breakoutFloorMicros", place);
        into.maxVolume = json.wholeLong(values, "maxVolume", place);
    }

    private static boolean allInts(JsonNode list) {
        for (JsonNode value : list) {
            if (!StrictJson.isInt(value)) {
                return false;
            }
        }
        return true;
    }
}
