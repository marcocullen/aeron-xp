package org.starquake.gateway;

import com.fasterxml.jackson.databind.JsonNode;
import org.starquake.json.StrictJson;
import org.starquake.refdata.CurrencyCode;
import org.starquake.refdata.PairRegistry;
import org.starquake.rfq.RfqReason;
import org.starquake.rfq.RfqRequest;
import org.starquake.rfq.Side;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** Reads what the page asks for, as {@link StrictJson} does: nothing is guessed or converted. Use it from any thread. */
final class RequestReader {
    private static final List<String> FIELDS = List.of("clientId", "pair", "baseCurrency", "side", "amount",
            "maxSpreadMilliBps", "maxQuoteAgeMillis", "maxResults");
    private static final StrictJson.Place<Problem> PLACE = Problem::new;

    private final PairRegistry pairs;
    private final Map<String, Integer> pairIds = new HashMap<>();
    private final Map<String, Integer> baseCurrencies = new HashMap<>();
    private final Map<String, Integer> sides = new HashMap<>();

    RequestReader(PairRegistry pairs) {
        this.pairs = pairs;
        for (int pairId = 1; pairId <= pairs.maxPairId(); pairId++) {
            pairIds.put(pairs.symbol(pairId), pairId);
            baseCurrencies.put(CurrencyCode.text(pairs.baseCurrency(pairId)), pairs.baseCurrency(pairId));
        }
        for (Side side : Side.values()) {
            sides.put(side.name(), side.id);
        }
    }

    /**
     * @param into     do not use it if something was reported
     * @param problems hears what is wrong
     */
    void read(byte[] text, RfqRequest into, List<Problem> problems) {
        StrictJson<Problem> json = new StrictJson<>();
        JsonNode root = json.parse(text, PLACE);
        if (root != null && json.hasExactly(root, FIELDS, PLACE)) {
            into.clientId = json.wholeInt(root, "clientId", PLACE);
            into.pairId = named(root, "pair", pairIds, RfqRequest.ANY_PAIR, "No such pair", json);
            into.baseCurrency = named(root, "baseCurrency", baseCurrencies, CurrencyCode.NONE,
                    "No pair has this base currency", json);
            into.side = named(root, "side", sides, 0, "Must be BUY, SELL or TWO_WAY", json);
            into.amount = json.wholeLong(root, "amount", PLACE);
            into.maxSpreadMilliBps = json.wholeInt(root, "maxSpreadMilliBps", PLACE);
            into.maxQuoteAgeMillis = json.wholeInt(root, "maxQuoteAgeMillis", PLACE);
            into.maxResults = json.wholeInt(root, "maxResults", PLACE);
            if (json.problemCount() == 0) {
                check(into, json);
            }
        }
        problems.addAll(json.problems());
    }

    /** The service checks it again. But it names one field, and here there is room for a sentence. */
    private void check(RfqRequest request, StrictJson<Problem> json) {
        RfqReason wrong = request.check(pairs);
        switch (wrong) {
            case NONE -> {
                if (request.amount > QuoteAnswer.MAX_WHOLE) {
                    json.report(PLACE, "amount", "Must be at most " + QuoteAnswer.MAX_WHOLE);
                }
            }
            case PAIR -> json.report(PLACE, "pair", "No such pair");
            case BASE_CURRENCY -> json.report(PLACE, "baseCurrency", "Not together with a pair");
            case SIDE -> json.report(PLACE, "side", "Must be BUY, SELL or TWO_WAY");
            case AMOUNT -> json.report(PLACE, "amount", "Must be above 0");
            case SPREAD -> json.report(PLACE, "maxSpreadMilliBps", "Must be 0, for no limit, or above");
            case AGE -> json.report(PLACE, "maxQuoteAgeMillis", "Must be 0, for no limit, or above");
            case MAX_RESULTS -> json.report(PLACE, "maxResults", "Must be 1 to " + RfqRequest.MAX_RESULTS);
            case CLIENT -> json.report(PLACE, "clientId", "No such client");
        }
    }

    /** @param ifNull what null stands for, or 0 if it stands for nothing */
    private static int named(JsonNode root, String field, Map<String, Integer> ids, int ifNull, String problem,
                             StrictJson<Problem> json) {
        JsonNode value = root.get(field);
        if (value.isNull() && !field.equals("side")) {
            return ifNull;
        }
        Integer id = value.isTextual() ? ids.get(value.textValue()) : null;
        if (id == null) {
            json.report(PLACE, field, problem);
            return ifNull;
        }
        return id;
    }
}
