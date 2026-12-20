package org.starquake.json;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.StreamReadFeature;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

/**
 * Reads JSON, from a request or from a saved file. It takes nothing for granted and converts nothing: a 1.5 for a whole
 * number, or a misspelt field, is a mistake to report and not to guess at. Use a new one for each text.
 *
 * @param <P> a problem, as it goes into the answer
 */
public final class StrictJson<P> {
    /** What the text at hand is about, so that a problem can say so. */
    public interface Place<P> {
        P problem(String field, String text);
    }

    private static final ObjectMapper JSON = JsonMapper.builder()
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .build();
    /**
     * A problem repeats text from the request. Without these two limits a small request could ask for an answer that
     * fills the memory.
     */
    public static final int MAX_PROBLEMS = 200;
    static final int MAX_TEXT_LENGTH = 200;
    private static final String NOT_WHOLE = "Must be a whole number, and not a huge one";

    private final List<P> problems = new ArrayList<>();
    /** Also those that are not in the list any more. */
    private int problemCount;

    /** What was wrong, up to {@link #MAX_PROBLEMS}. */
    public List<P> problems() {
        return problems;
    }

    public int problemCount() {
        return problemCount;
    }

    /** Whether there is no point in looking for more. */
    public boolean isFull() {
        return problemCount >= MAX_PROBLEMS;
    }

    /** @return null if it is not JSON, which is then reported */
    public JsonNode parse(byte[] json, Place<P> place) {
        try {
            return JSON.readTree(json);
        } catch (IOException e) {
            String reason = e instanceof JsonProcessingException notJson
                    ? notJson.getOriginalMessage() : e.getMessage();
            report(place, null, "Not valid JSON: " + reason);
            return null;
        }
    }

    public boolean hasExactly(JsonNode node, List<String> fields, Place<P> place) {
        if (!node.isObject()) {
            report(place, null, "Must be an object with " + String.join(", ", fields));
            return false;
        }
        int problemsBefore = problemCount;
        for (String field : fields) {
            if (!node.has(field)) {
                report(place, field, "Missing");
            }
        }
        node.fieldNames().forEachRemaining(field -> {
            if (!fields.contains(field)) {
                report(place, field, "Unknown field");
            }
        });
        return problemCount == problemsBefore;
    }

    /** Whether it is a list of 1 to so many. */
    public boolean isList(JsonNode list, int most, String field, Place<P> place) {
        if (!list.isArray() || list.isEmpty() || list.size() > most) {
            report(place, field, "Must be a list of 1 to " + most);
            return false;
        }
        return true;
    }

    public boolean yesOrNo(JsonNode node, String field, Place<P> place) {
        JsonNode value = node.get(field);
        if (!value.isBoolean()) {
            report(place, field, "Must be true or false");
        }
        return value.booleanValue();
    }

    public int wholeInt(JsonNode node, String field, Place<P> place) {
        JsonNode value = node.get(field);
        if (!isInt(value)) {
            report(place, field, NOT_WHOLE);
        }
        return value.intValue();
    }

    public long wholeLong(JsonNode node, String field, Place<P> place) {
        JsonNode value = node.get(field);
        if (!value.isIntegralNumber() || !value.canConvertToLong()) {
            report(place, field, NOT_WHOLE);
        }
        return value.longValue();
    }

    public void report(Place<P> place, String field, String text) {
        problemCount++;
        if (problems.size() < MAX_PROBLEMS) {
            problems.add(place.problem(shortened(field), shortened(text)));
        }
    }

    public static String shortened(String text) {
        return text == null || text.length() <= MAX_TEXT_LENGTH ? text : text.substring(0, MAX_TEXT_LENGTH) + "...";
    }

    public static boolean isInt(JsonNode value) {
        return value.isIntegralNumber() && value.canConvertToInt();
    }
}
