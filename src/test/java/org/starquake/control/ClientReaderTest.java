package org.starquake.control;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.starquake.config.ClientRecord;
import org.starquake.config.Overlay;
import org.starquake.json.StrictJson;
import org.starquake.refdata.PairRegistry;

import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.starquake.control.ClientRequests.CLIENT;
import static org.starquake.control.ClientRequests.OVERLAY;
import static org.starquake.control.ClientRequests.changes;
import static org.starquake.control.ClientRequests.client;

class ClientReaderTest {
    private static final List<ClientRecord> KNOWN = StartingClients.all();

    private final ClientReader reader = new ClientReader(PairRegistry.DEFAULT);

    @Test
    void readsEveryFieldAndTakesNameAndTierFromWhatIsKnown() {
        List<ClientRecord> clients = read(changes(client(2, 1_797_678_000_000L, """
                {"pairs":{"USDJPY":{"maxAmount":9007199254740991,"minSpreadTicks":4,"skewTicks":-5,"markupTicks":-50,
                  "enabled":false}},
                 "general":{"enabled":true,"markupTicks":200,"skewTicks":100,"minSpreadTicks":5000,"maxAmount":1},
                 "maxRequestsPerSecond":10000}""")));

        assertEquals(List.of(), reader.problems());
        ClientRecord client = clients.getFirst();
        assertEquals(2, client.clientId);
        assertEquals(2, client.tierId);
        assertEquals("Gold client 2", client.name());
        assertEquals(1_797_678_000_000L, client.revision);
        assertEquals(10_000, client.maxRequestsPerSecond);
        assertOverlay(client.general, true, 200, 100, 5_000, 1);
        assertTrue(client.hasOwn(3));
        assertOverlay(client.overlay(3), false, -50, -5, 4, 9_007_199_254_740_991L);
        assertFalse(client.hasOwn(1));
    }

    private static void assertOverlay(Overlay overlay, boolean enabled, int markup, int skew, int spread, long amount) {
        assertEquals(List.of(enabled, markup, skew, spread, amount), List.of(overlay.enabled, overlay.markupTicks,
                overlay.skewTicks, overlay.minSpreadTicks, overlay.maxAmount));
    }

    @Test
    void aPairThatIsLeftOutHasNoSettingAnyMore() {
        ClientRecord known = new ClientRecord();
        known.copyFrom(KNOWN.getFirst());
        known.own(5).copyFrom(known.general);
        List<ClientRecord> clients =
                reader.changes(changes(client(1, 1, CLIENT)).getBytes(StandardCharsets.UTF_8), id -> known);
        assertTrue(clients.getFirst().hasOwn(1));
        assertFalse(clients.getFirst().hasOwn(5));
        assertTrue(known.hasOwn(5), "what is known is only read");
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "nonsense", "null", "[]", "{}", "{\"changes\":[]}", "{\"changes\":{}}",
            "{\"changes\":[null]}", "{\"changes\":[3]}", "{\"changes\":[{}]}", "{\"changes\":[],\"changes\":[]}",
            "{\"changes\":[{\"id\":1,\"basedOnRevision\":1,\"client\":null}]}"})
    void refusesWhatIsNotARequest(String text) {
        assertFalse(problems(text).isEmpty());
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '\'', value = {
            // The first one is in the general setting.
            "\"enabled\":true | \"enabled\":1 | '' | enabled",
            "\"markupTicks\":3 | \"markupTicks\":-51 | '' | markupTicks",
            "\"markupTicks\":3 | \"markupTicks\":201 | '' | markupTicks",
            "\"markupTicks\":3 | \"markupTicks\":1.0 | '' | markupTicks",
            "\"skewTicks\":0 | \"skewTicks\":101 | '' | skewTicks",
            "\"skewTicks\":0 | \"skewTicks\":-101 | '' | skewTicks",
            "\"skewTicks\":0 | \"skewTicks\":4294967296 | '' | skewTicks",
            "\"skewTicks\":0, | '' | '' | skewTicks",
            "\"minSpreadTicks\":1 | \"minSpreadTicks\":0 | '' | minSpreadTicks",
            "\"minSpreadTicks\":1 | \"minSpreadTicks\":5001 | '' | minSpreadTicks",
            "\"maxAmount\":25000000 | \"maxAmount\":0 | '' | maxAmount",
            "\"maxAmount\":25000000 | \"maxAmount\":9007199254740992 | '' | maxAmount",
            "\"maxAmount\":25000000 | \"maxAmount\":1,\"colour\":1 | '' | colour",
            "\"maxRequestsPerSecond\":500 | \"maxRequestsPerSecond\":0 | '' | maxRequestsPerSecond",
            "\"maxRequestsPerSecond\":500 | \"maxRequestsPerSecond\":10001 | '' | maxRequestsPerSecond",
            "\"maxRequestsPerSecond\":500 | \"maxRequestsPerSecond\":null | '' | maxRequestsPerSecond",
            "\"maxRequestsPerSecond\":500 | \"tier\":1,\"maxRequestsPerSecond\":500 | '' | tier",
            "\"EURUSD\":{\"enabled\":true | \"EURUSD\":{\"enabled\":null | EURUSD | enabled",
            "\"EURUSD\":{ | \"EURXXX\":{ | EURXXX | ''",
    })
    void saysWhereItIsWrong(String good, String bad, String pair, String field) {
        int at = CLIENT.indexOf(good);
        assertTrue(at >= 0);
        String broken = CLIENT.substring(0, at) + bad + CLIENT.substring(at + good.length());

        List<ClientProblem> problems = problems(changes(client(2, 1, broken)));

        assertEquals(1, problems.size(), problems.toString());
        ClientProblem problem = problems.getFirst();
        assertEquals(2, problem.client());
        assertEquals(pair.isEmpty() ? null : pair, problem.pair());
        assertEquals(field.isEmpty() ? null : field, problem.field());
    }

    @Test
    void refusesClientsThatAreNotThereOrThereTwice() {
        assertEquals("id", problems(changes(client(5_001, 1, CLIENT))).getFirst().field());
        ClientReader other = new ClientReader(PairRegistry.DEFAULT);
        other.changes(changes(client(7, 1, CLIENT), client(8, 1, CLIENT), client(7, 1, CLIENT))
                .getBytes(StandardCharsets.UTF_8), id -> KNOWN.get(id - 1));
        assertEquals(List.of(7), other.problems().stream().map(ClientProblem::client).toList());
    }

    @Test
    void refusesTooManyAtOnce() {
        String one = client(1, 1, CLIENT);
        List<ClientProblem> problems =
                problems(changes(Collections.nCopies(ClientReader.MAX_CHANGES + 1, one).toArray(String[]::new)));
        assertEquals(1, problems.size());
        assertTrue(problems.getFirst().text().contains("1000"), problems.toString());
    }

    /** The answer repeats the request's own text, so it could be far larger than the request. */
    @Test
    void theAnswerToABadRequestStaysSmall() throws Exception {
        StringBuilder own = new StringBuilder();
        for (int i = 0; i < 5_000; i++) {
            own.append(i > 0 ? "," : "").append('"').append("x".repeat(300)).append(i).append("\":").append(OVERLAY);
        }
        List<ClientProblem> problems = problems(changes(
                client(1, 1, CLIENT.replaceFirst("\"pairs\":\\{.*", "\"pairs\":{" + own + "}}"))));
        assertEquals(StrictJson.MAX_PROBLEMS, problems.size());
        assertTrue(new ObjectMapper().writeValueAsString(problems).length() < 100_000);
    }

    private List<ClientProblem> problems(String text) {
        read(text);
        return reader.problems();
    }

    private List<ClientRecord> read(String text) {
        return reader.changes(text.getBytes(StandardCharsets.UTF_8),
                id -> id >= 1 && id <= KNOWN.size() ? KNOWN.get(id - 1) : null);
    }
}
