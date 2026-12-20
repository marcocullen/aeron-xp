package org.starquake.control;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.starquake.config.TierConfig;
import org.starquake.json.StrictJson;
import org.starquake.refdata.PairRegistry;

import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.starquake.control.Requests.CONFIG;
import static org.starquake.control.Requests.cell;
import static org.starquake.control.Requests.changes;

class CellReaderTest {
    private final CellReader reader = new CellReader(PairRegistry.DEFAULT, "changes", "basedOnRevision");

    @Test
    void readsEveryField() {
        List<TierConfig> cells = read(changes(cell("USDJPY", 4, 1_797_678_000_000L, """
                {"maxVolume":9000000,"enabled":false,"markupTicks":[9,10,11,12],"minSpreadTicks":3,"maxSpreadTicks":4,
                 "skewTicks":-5,"intervalMicros":7,"breakoutMilliBps":8,"breakoutFloorMicros":6}""")));

        assertEquals(List.of(), reader.problems());
        TierConfig cell = cells.getFirst();
        assertEquals(3, cell.pairId);
        assertEquals(4, cell.tierId);
        assertEquals(1_797_678_000_000L, cell.revision);
        assertFalse(cell.enabled);
        assertArrayEquals(new int[]{9, 10, 11, 12}, cell.markupTicks);
        assertEquals(List.of(3, 4, -5, 7, 8, 6), List.of(cell.minSpreadTicks, cell.maxSpreadTicks, cell.skewTicks,
                cell.intervalMicros, cell.breakoutMilliBps, cell.breakoutFloorMicros));
        assertEquals(9_000_000, cell.maxVolume);
    }

    @ParameterizedTest
    @ValueSource(strings = {"", " ", "nonsense", "null", "[]", "3", "{}", "{\"changes\":[]}", "{\"changes\":{}}",
            "{\"changes\":[null]}", "{\"changes\":[3]}", "{\"changes\":[{}]}", "{\"changes\":[],\"changes\":[]}",
            "{\"changes\":[{\"pair\":\"EURUSD\""})
    void refusesWhatIsNotARequest(String text) {
        assertFalse(problems(text).isEmpty());
    }

    @Test
    void refusesWhatFollowsTheRequestAndBytesThatAreNotText() {
        String good = changes(cell("EURUSD", 1, 1, CONFIG));
        assertFalse(problems(good + good).isEmpty());
        CellReader other = new CellReader(PairRegistry.DEFAULT, "changes", "basedOnRevision");
        other.read(new byte[]{0, 0, 0, 123, -1, -1, -1, -1});
        assertFalse(other.problems().isEmpty());
        CellReader deep = new CellReader(PairRegistry.DEFAULT, "changes", "basedOnRevision");
        deep.read("[".repeat(500_000).getBytes(StandardCharsets.UTF_8));
        assertFalse(deep.problems().isEmpty());
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '\'', value = {
            "\"enabled\":true | \"enabled\":1 | enabled",
            "\"enabled\":true | \"enabled\":\"true\" | enabled",
            "\"enabled\":true, | '' | enabled",
            "\"skewTicks\":0 | \"skewTicks\":1.5 | skewTicks",
            "\"skewTicks\":0 | \"skewTicks\":1.0 | skewTicks",
            "\"skewTicks\":0 | \"skewTicks\":\"1\" | skewTicks",
            "\"skewTicks\":0 | \"skewTicks\":null | skewTicks",
            "\"skewTicks\":0 | \"skewTicks\":101 | skewTicks",
            "\"skewTicks\":0 | \"skewTicks\":4294967296 | skewTicks",
            "\"skewTicks\":0 | \"skewTicks\":0,\"colour\":1 | colour",
            "25000000 | 99999999999999999999999 | maxVolume",
            "25000000 | 1e7 | maxVolume",
            "[0,1,2,4] | [0,1,2] | markupTicks",
            "[0,1,2,4] | [0,1,2,4,5] | markupTicks",
            "[0,1,2,4] | [0,1,2,4.5] | markupTicks",
            "[0,1,2,4] | 4 | markupTicks",
    })
    void saysWhichFieldIsWrong(String good, String bad, String field) {
        String config = CONFIG.replace(good, bad);
        assertFalse(config.equals(CONFIG));

        List<Problem> problems = problems(changes(cell("EURUSD", 2, 1, config)));

        assertEquals(1, problems.size(), problems.toString());
        assertEquals("EURUSD", problems.getFirst().pair());
        assertEquals(2, problems.getFirst().tier());
        assertEquals(field, problems.getFirst().field());
    }

    @ParameterizedTest
    @CsvSource({"EURXXX, 1, pair", "EUR, 1, pair", "eurusd, 1, pair", "EURUSD, 0, tier", "EURUSD, 5, tier",
            "EURUSD, -1, tier"})
    void refusesACellThatCannotBeEdited(String pair, int tier, String field) {
        List<Problem> problems = problems(changes(cell(pair, tier, 1, CONFIG)));
        assertEquals(List.of(field), problems.stream().map(Problem::field).toList());
    }

    @Test
    void refusesTheSameCellTwiceAndReportsEveryProblem() {
        List<Problem> problems = problems(changes(cell("EURUSD", 1, 1, CONFIG), cell("GBPUSD", 1, 1, "{}"),
                cell("EURUSD", 1, 1, CONFIG)));
        assertEquals(10, problems.size(), "nine missing fields and one cell that is there twice");
        assertEquals("EURUSD", problems.getLast().pair());
    }

    @Test
    void refusesMoreChangesThanThereAreCells() {
        String one = cell("EURUSD", 1, 1, CONFIG);
        assertEquals(1, problems(changes(Collections.nCopies(113, one).toArray(String[]::new))).size());
        assertTrue(reader.problems().getFirst().text().contains("112"));
    }

    /** The answer repeats the request's own text, so it could be far larger than the request. */
    @Test
    void theAnswerToASmallRequestStaysSmall() throws Exception {
        String longName = "x".repeat(100_000);
        StringBuilder fields = new StringBuilder("{");
        for (int i = 0; i < 100_000; i++) {
            fields.append("\"").append(i).append("\":1,");
        }
        fields.append("\"").append(longName).append("\":1}");
        for (String request : List.of(changes(cell(longName, 1, 1, fields.toString())),
                changes(Collections.nCopies(112, cell(longName, 1, 1, "{}")).toArray(String[]::new)),
                changes(cell("EURUSD", 1, 1, "{\"" + longName + "\":1,\"" + longName + "\":1}")), longName)) {
            CellReader each = new CellReader(PairRegistry.DEFAULT, "changes", "basedOnRevision");
            each.read(request.getBytes(StandardCharsets.UTF_8));
            assertFalse(each.problems().isEmpty());
            assertTrue(each.problems().size() <= StrictJson.MAX_PROBLEMS);
            int answer = new ObjectMapper().writeValueAsString(each.problems()).length();
            assertTrue(answer < 200_000, "answer of " + answer);
        }
    }

    @Test
    void aMistakeAfterTheLastOneListedStillCounts() {
        StringBuilder unknown = new StringBuilder(CONFIG.substring(0, CONFIG.length() - 1));
        for (int i = 0; i < StrictJson.MAX_PROBLEMS - 1; i++) {
            unknown.append(",\"").append(i).append("\":1");
        }
        // The list becomes full in the middle of the second cell.
        assertEquals(StrictJson.MAX_PROBLEMS, problems(changes(cell("EURUSD", 1, 1, unknown + "}"),
                cell("EURXXX", 9, 1, "{}"), cell("EURXXX", 9, 1, CONFIG))).size());
    }

    private List<Problem> problems(String text) {
        read(text);
        return reader.problems();
    }

    private List<TierConfig> read(String text) {
        return reader.read(text.getBytes(StandardCharsets.UTF_8));
    }
}
