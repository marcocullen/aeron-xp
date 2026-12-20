package org.starquake.gateway;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.starquake.refdata.CurrencyCode;
import org.starquake.refdata.PairRegistry;
import org.starquake.rfq.RfqRequest;
import org.starquake.rfq.Side;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

class RequestReaderTest {
    private static final ObjectMapper JSON = new ObjectMapper();

    private final ObjectNode sample =
            (ObjectNode) JSON.readTree(Files.readString(Path.of("dashboard/sample-rfq.json"))).get("request");
    private final RfqRequest request = new RfqRequest();

    RequestReaderTest() throws IOException {
    }

    private List<Problem> read(String text) {
        List<Problem> problems = new ArrayList<>();
        new RequestReader(PairRegistry.DEFAULT).read(text.getBytes(StandardCharsets.UTF_8), request, problems);
        return problems;
    }

    @Test
    void theRequestOfTheSample() {
        assertEquals(List.of(), read(sample.toString()));
        assertEquals(2, request.clientId);
        assertEquals(RfqRequest.ANY_PAIR, request.pairId);
        assertEquals(CurrencyCode.of("EUR"), request.baseCurrency);
        assertEquals(Side.SELL.id, request.side);
        assertEquals(10_000_000, request.amount);
        assertEquals(3, request.maxResults);
    }

    @Test
    void everyFieldGetsWhereItBelongs() throws IOException {
        assertEquals(List.of(), read("""
                {"maxResults":10,"maxQuoteAgeMillis":700,"maxSpreadMilliBps":1500,"amount":9007199254740991,
                "side":"TWO_WAY","baseCurrency":null,"pair":"CHFJPY","clientId":-1}"""));
        assertEquals(-1, request.clientId, "for the service to say that nobody has it");
        assertEquals(28, request.pairId);
        assertEquals(CurrencyCode.NONE, request.baseCurrency);
        assertEquals(Side.TWO_WAY.id, request.side);
        assertEquals(9_007_199_254_740_991L, request.amount);
        assertEquals(1_500, request.maxSpreadMilliBps);
        assertEquals(700, request.maxQuoteAgeMillis);
        assertEquals(10, request.maxResults);
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "clientId | \"2\"", "clientId | 2.0", "clientId | null", "clientId | 2147483648",
            "pair | \"eurusd\"", "pair | \"\"", "pair | 1", "pair | \"USDEUR\"", "pair | [\"EURUSD\"]",
            "baseCurrency | \"JPY\"", "baseCurrency | \"EURO\"", "baseCurrency | \"<b>\"", "baseCurrency | 0",
            "side | null", "side | \"sell\"", "side | 1",
            "amount | 0", "amount | -1", "amount | 1.5", "amount | 9007199254740992", "amount | 1e30", "amount | true",
            "maxSpreadMilliBps | -1", "maxSpreadMilliBps | 3000000000", "maxSpreadMilliBps | null",
            "maxQuoteAgeMillis | -1", "maxQuoteAgeMillis | \"0\"",
            "maxResults | 0", "maxResults | 11", "maxResults | {}"})
    void aWrongValueIsReportedWithItsField(String field, String value) throws IOException {
        sample.set(field, JSON.readTree(value));
        List<Problem> problems = read(sample.toString());
        assertEquals(1, problems.size(), problems.toString());
        assertEquals(field, problems.getFirst().field());
    }

    @Test
    void whatIsNotTheRequestAtAll() {
        for (String text : new String[]{"", "null", "[]", "{", sample + "{}", sample.toString().replace("{", "{\"amount\":1,"),
                "[".repeat(2_000)}) {
            assertEquals(1, read(text).size(), text);
        }
        assertEquals("tier", read(sample.deepCopy().put("tier", 1).toString()).getFirst().field());
        ObjectNode both = sample.deepCopy().put("pair", "EURUSD");
        assertEquals("baseCurrency", read(both.toString()).getFirst().field());
        sample.remove("side");
        assertEquals("side", read(sample.toString()).getFirst().field());
    }
}
