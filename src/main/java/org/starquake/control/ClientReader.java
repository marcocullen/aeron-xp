package org.starquake.control;

import com.fasterxml.jackson.databind.JsonNode;
import org.starquake.config.ClientRecord;
import org.starquake.config.Overlay;
import org.starquake.config.OverlayProblem;
import org.starquake.json.StrictJson;
import org.starquake.refdata.ClientTier;
import org.starquake.refdata.PairRegistry;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.IntFunction;

/** Reads clients, from a request or from what was saved, as {@link StrictJson} does. Use a new one for each text. */
final class ClientReader {
    /** In one request. */
    static final int MAX_CHANGES = 1_000;
    private static final int MAX_SAVED = 1_000_000;
    /** What the page can hold without rounding. */
    static final long MAX_AMOUNT = (1L << 53) - 1;
    private static final List<String> OVERLAY_FIELDS =
            List.of("enabled", "markupTicks", "skewTicks", "minSpreadTicks", "maxAmount");
    private static final StrictJson.Place<ClientProblem> WHOLE = place(null, null);

    /** A request that was taken, as the log has it. The revision of each client is the one it was based on. */
    record Logged(String time, long revision, List<ClientRecord> changes) {
    }

    private final PairRegistry pairs;
    private final Map<String, Integer> pairIds = new HashMap<>();
    private final StrictJson<ClientProblem> json = new StrictJson<>();

    ClientReader(PairRegistry pairs) {
        this.pairs = pairs;
        for (int pairId = 1; pairId <= pairs.maxPairId(); pairId++) {
            pairIds.put(pairs.symbol(pairId), pairId);
        }
    }

    /** If there is anything here, do not use what was returned. */
    List<ClientProblem> problems() {
        return json.problems();
    }

    /**
     * A request.
     *
     * @param known gives the client with an id, or null. Name and tier are taken from it, as nobody can change them
     * @return the clients as they should be. The revision of each is the one it was based on
     */
    List<ClientRecord> changes(byte[] text, IntFunction<ClientRecord> known) {
        JsonNode root = json.parse(text, WHOLE);
        return root != null && json.hasExactly(root, List.of("changes"), WHOLE)
                ? changes(root.get("changes"), known) : List.of();
    }

    /** A line of the log. */
    Logged logged(byte[] text, IntFunction<ClientRecord> known) {
        JsonNode root = json.parse(text, WHOLE);
        if (root == null || !json.hasExactly(root, List.of("time", "revision", "changes"), WHOLE)) {
            return null;
        }
        if (!root.get("time").isTextual()) {
            json.report(WHOLE, "time", "Must be text");
        }
        return new Logged(root.get("time").asText(), json.wholeLong(root, "revision", WHOLE),
                changes(root.get("changes"), known));
    }

    private List<ClientRecord> changes(JsonNode list, IntFunction<ClientRecord> known) {
        List<ClientRecord> changes = new ArrayList<>();
        if (!json.isList(list, MAX_CHANGES, "changes", WHOLE)) {
            return changes;
        }
        Set<Integer> seen = new HashSet<>();
        for (JsonNode node : list) {
            if (json.isFull()) {
                break;
            }
            Integer id = id(node);
            StrictJson.Place<ClientProblem> place = place(id, null);
            if (!json.hasExactly(node, List.of("id", "basedOnRevision", "client"), place)) {
                continue;
            }
            ClientRecord client = new ClientRecord();
            ClientRecord now = id == null ? null : known.apply(id);
            if (now == null) {
                json.report(place, "id", "No such client");
            } else {
                client.copyFrom(now);
                if (!seen.add(id)) {
                    json.report(place, null, "More than once in the list");
                }
            }
            client.revision = json.wholeLong(node, "basedOnRevision", place);
            JsonNode values = node.get("client");
            if (json.hasExactly(values, List.of("maxRequestsPerSecond", "general", "pairs"), place)) {
                readValues(values, client, id, place);
            }
            changes.add(client);
        }
        return changes;
    }

    /** The whole list, in which every client has a name, a tier and a revision of its own. */
    List<ClientRecord> saved(byte[] text) {
        List<ClientRecord> clients = new ArrayList<>();
        JsonNode root = json.parse(text, WHOLE);
        if (root == null || !json.hasExactly(root, List.of("clients"), WHOLE)
                || !json.isList(root.get("clients"), MAX_SAVED, "clients", WHOLE)) {
            return clients;
        }
        Set<Integer> seen = new HashSet<>();
        for (JsonNode node : root.get("clients")) {
            if (json.isFull()) {
                break;
            }
            Integer id = id(node);
            StrictJson.Place<ClientProblem> place = place(id, null);
            if (!json.hasExactly(node, List.of("id", "name", "tier", "revision", "maxRequestsPerSecond", "general",
                    "pairs"), place)) {
                continue;
            }
            ClientRecord client = new ClientRecord();
            client.clientId = json.wholeInt(node, "id", place);
            client.tierId = json.wholeInt(node, "tier", place);
            client.revision = json.wholeLong(node, "revision", place);
            String name = node.get("name").textValue();
            if (name == null || name.isBlank()
                    || name.getBytes(StandardCharsets.UTF_8).length > ClientRecord.MAX_NAME_BYTES) {
                json.report(place, "name", "Must be text of 1 to " + ClientRecord.MAX_NAME_BYTES + " bytes");
            } else {
                client.name(name);
            }
            if (client.clientId <= 0) {
                report(place, OverlayProblem.CLIENT_ID);
            } else if (!seen.add(client.clientId)) {
                json.report(place, null, "More than once in the list");
            }
            if (!ClientTier.isKnown(client.tierId) || client.tierId == ClientTier.HOUSE.id) {
                report(place, OverlayProblem.TIER);
            }
            if (client.revision < 1 || client.revision > ConfigFiles.MAX_REVISION) {
                json.report(place, "revision", "Cannot be " + client.revision);
            }
            readValues(node, client, id, place);
            clients.add(client);
        }
        return clients;
    }

    private static Integer id(JsonNode node) {
        JsonNode id = node.path("id");
        return StrictJson.isInt(id) ? id.intValue() : null;
    }

    /** @param node has all the fields */
    private void readValues(JsonNode node, ClientRecord into, Integer id, StrictJson.Place<ClientProblem> place) {
        int problemsBefore = json.problemCount();
        into.maxRequestsPerSecond = json.wholeInt(node, "maxRequestsPerSecond", place);
        if (json.problemCount() == problemsBefore && (into.maxRequestsPerSecond < 1
                || into.maxRequestsPerSecond > ClientRecord.MAX_REQUESTS_PER_SECOND)) {
            report(place, OverlayProblem.RATE);
        }
        readOverlay(node.get("general"), into.general, place);
        into.removeAllOwn();
        JsonNode own = node.get("pairs");
        if (!own.isObject()) {
            json.report(place, "pairs", "Must be an object with a setting for each pair that has its own");
            return;
        }
        own.properties().forEach(each -> {
            StrictJson.Place<ClientProblem> pair = place(id, each.getKey());
            Integer pairId = pairIds.get(each.getKey());
            if (pairId == null) {
                json.report(pair, null, "No such pair");
            } else {
                readOverlay(each.getValue(), into.own(pairId), pair);
            }
        });
    }

    private void readOverlay(JsonNode node, Overlay into, StrictJson.Place<ClientProblem> place) {
        int problemsBefore = json.problemCount();
        if (!json.hasExactly(node, OVERLAY_FIELDS, place)) {
            return;
        }
        into.enabled = json.yesOrNo(node, "enabled", place);
        into.markupTicks = json.wholeInt(node, "markupTicks", place);
        into.skewTicks = json.wholeInt(node, "skewTicks", place);
        into.minSpreadTicks = json.wholeInt(node, "minSpreadTicks", place);
        into.maxAmount = json.wholeLong(node, "maxAmount", place);
        if (json.problemCount() > problemsBefore) {
            return;
        }
        OverlayProblem problem = into.check();
        if (problem != OverlayProblem.NONE) {
            report(place, problem);
        } else if (into.maxAmount > MAX_AMOUNT) {
            json.report(place, "maxAmount", "Largest amount must be at most " + MAX_AMOUNT);
        }
    }

    private void report(StrictJson.Place<ClientProblem> place, OverlayProblem problem) {
        json.report(place, problem.field, problem.text);
    }

    private static StrictJson.Place<ClientProblem> place(Integer client, String pair) {
        return (field, text) -> new ClientProblem(client, StrictJson.shortened(pair), field, text);
    }
}
