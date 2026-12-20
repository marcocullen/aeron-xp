package org.starquake.gateway;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.starquake.refdata.PairRegistry;
import org.starquake.rfq.RfqAnswer;
import org.starquake.rfq.RfqReason;
import org.starquake.rfq.RfqStatus;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** The messages of the page, against the sample that the page and its mock are tested with. */
class QuoteAnswerTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final long RECEIVED = 9_000_000_000_000L;

    private final JsonNode sample = JSON.readTree(Files.readString(Path.of("dashboard/sample-rfq.json")));

    QuoteAnswerTest() throws IOException {
    }

    /** As it comes off the wire. */
    private RfqAnswer answerOf(JsonNode from) {
        RfqAnswer answer = new RfqAnswer();
        answer.status = RfqStatus.valueOf(from.get("status").textValue()).id;
        answer.reason = from.get("reason").isNull() ? 0 : RfqReason.valueOf(from.get("reason").textValue()).id;
        answer.instanceId = from.get("instance").intValue();
        answer.clientId = from.get("clientId").intValue();
        answer.clientRevision = from.get("clientRevision").longValue();
        long flight = 64_000;
        answer.sendTimeNanos = RECEIVED - flight;
        answer.startTimeNanos = answer.sendTimeNanos - from.get("serviceNanos").longValue();
        for (JsonNode match : from.get("matches")) {
            int i = answer.matchCount++;
            JsonNode journey = match.get("journey");
            answer.pairIds[i] = match.get("pair").textValue().equals("EURUSD") ? 1 : 8;
            answer.volumes[i] = match.get("amount").longValue();
            answer.bids[i] = match.get("bid").longValue();
            answer.asks[i] = match.get("ask").longValue();
            answer.quoteSequences[i] = match.get("sequence").longValue();
            answer.configRevisions[i] = match.get("configRevision").longValue();
            answer.heldNanos[i] = journey.get("throttleNanos").longValue();
            answer.storeTimeNanos[i] = answer.startTimeNanos - journey.get("shelfNanos").longValue();
            answer.quoteSendTimeNanos[i] = answer.storeTimeNanos[i] - journey.get("toServiceNanos").longValue();
            answer.newestReceiveTimeNanos[i] = answer.quoteSendTimeNanos[i] - journey.get("pricingNanos").longValue()
                    - answer.heldNanos[i];
            answer.newestSourceTimeNanos[i] = answer.newestReceiveTimeNanos[i]
                    - journey.get("marketToEngineNanos").longValue();
        }
        return answer;
    }

    @Test
    void anAnswerIsExactlyTheSample() throws IOException {
        for (String name : new String[]{"answer", "noMatch"}) {
            JsonNode wanted = sample.get(name);
            QuoteAnswer answer = QuoteAnswer.of(answerOf(wanted), RECEIVED, wanted.get("roundTripNanos").longValue(), 1,
                    PairRegistry.DEFAULT).withGatewayNanos(wanted.get("gatewayNanos").longValue());
            assertEquals(wanted.toString(), JSON.writeValueAsString(answer));
        }
        JsonNode wanted = sample.get("noAnswer");
        assertEquals(wanted.toString(), JSON.writeValueAsString(new GatewayHandlers.NoAnswer("NO_ANSWER",
                wanted.get("attempts").intValue(), wanted.get("gatewayNanos").longValue())));
    }

    @Test
    void namesOfClientsHaveTheShapeOfTheSample() throws IOException {
        JsonNode wanted = sample.get("clients");
        JsonNode found = JSON.readTree(JSON.writeValueAsString(new ClientNames(PairRegistry.DEFAULT).find("")));
        assertEquals(wanted.get("tiers"), found.get("tiers"));
        assertEquals(wanted.get("pairs").get(0), found.get("pairs").get(0));
        assertEquals(wanted.propertyStream().map(java.util.Map.Entry::getKey).toList(),
                found.propertyStream().map(java.util.Map.Entry::getKey).toList());
    }

    private QuoteAnswer.Match first(RfqAnswer answer, long roundTrip) {
        return QuoteAnswer.of(answer, RECEIVED, roundTrip, 1, PairRegistry.DEFAULT).matches().getFirst();
    }

    @Test
    void withoutOneClockThereIsNoJourneyAndTheAgeIsTheMostItCanBe() {
        RfqAnswer answer = answerOf(sample.get("answer"));
        long roundTrip = 151_000;
        assertNotNull(first(answer, roundTrip).journey());
        long atMost = 1_250_000 + roundTrip;

        // The service says that it cannot tell. What it measured itself still counts.
        answer.newestSourceTimeNanos[0] = RfqAnswer.UNKNOWN_TIME;
        assertNull(first(answer, roundTrip).journey());
        assertEquals(1_250_000 + 2_100 + 64_000, first(answer, roundTrip).ageNanos());

        // It thinks that it can, but it is on another machine than we are.
        for (long off : new long[]{-5_000_000_000L, 5_000_000_000L, -64_001, 84_901}) {
            RfqAnswer other = answerOf(sample.get("answer"));
            other.startTimeNanos -= off;
            other.sendTimeNanos -= off;
            other.storeTimeNanos[0] -= off;
            assertNull(first(other, roundTrip).journey(), "off by " + off);
            assertEquals(atMost, first(other, roundTrip).ageNanos());
        }
    }

    @Test
    void aNumberThatABrowserWouldRoundIsRefused() {
        RfqAnswer answer = answerOf(sample.get("answer"));
        answer.bids[0] = QuoteAnswer.MAX_WHOLE - 1;
        answer.asks[0] = QuoteAnswer.MAX_WHOLE;
        assertEquals(QuoteAnswer.MAX_WHOLE, first(answer, 151_000).ask());
        answer.asks[0]++;
        assertThrows(IllegalArgumentException.class, () -> first(answer, 151_000));
        RfqAnswer revision = answerOf(sample.get("answer"));
        revision.clientRevision = Long.MAX_VALUE;
        assertThrows(IllegalArgumentException.class, () -> first(revision, 151_000));
        RfqAnswer reason = answerOf(sample.get("answer"));
        reason.reason = 99;
        assertThrows(IllegalArgumentException.class, () -> first(reason, 151_000));
    }
}
