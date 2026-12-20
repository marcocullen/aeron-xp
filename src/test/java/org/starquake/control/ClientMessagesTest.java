package org.starquake.control;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.starquake.config.ClientRecord;
import org.starquake.refdata.PairRegistry;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The messages of the page, against the sample that the page and its mock are tested with. */
class ClientMessagesTest {
    private static final ObjectMapper JSON = new ObjectMapper();

    private final JsonNode sample = JSON.readTree(Files.readString(Path.of("dashboard/sample-clients.json")));

    ClientMessagesTest() throws IOException {
    }

    /** The clients of the sample are read as a saved list, and must give the sample again, to the letter. */
    @Test
    void whatWasFoundIsExactlyTheSample() {
        JsonNode found = sample.get("found");
        List<String> symbols = new ArrayList<>();
        found.get("pairs").forEach(pair -> symbols.add(pair.get("symbol").textValue()));
        PairRegistry pairs = new PairRegistry(symbols);
        ClientReader reader = new ClientReader(pairs);
        List<ClientRecord> clients = reader.saved(JSON.createObjectNode()
                .set("clients", found.get("clients")).toString().getBytes(StandardCharsets.UTF_8));
        assertEquals(List.of(), reader.problems());

        assertEquals(found.toString(), FoundClients.of(5_000, 5_000, clients, pairs).json());
    }

    @Test
    void theEventIsExactlyTheSample() {
        JsonNode event = sample.get("events");
        List<ClientEvent.Instance> instances = new ArrayList<>();
        for (JsonNode each : event.get("instances")) {
            instances.add(new ClientEvent.Instance(each.get("instance").intValue(), each.get("clientCount").intValue(),
                    ClientEvent.hex(Long.parseUnsignedLong(each.get("digest").textValue(), 16)),
                    each.get("revision").isNull() ? null : each.get("revision").longValue(),
                    each.get("ready").booleanValue(), each.get("live").booleanValue(),
                    each.get("ageMillis").longValue()));
        }
        assertEquals(event.toString(), new ClientEvent(event.get("time").longValue(),
                event.get("clientCount").intValue(), event.get("digest").textValue(),
                event.get("revision").longValue(), instances).json());
    }

    @Test
    void theRequestOfTheSampleCanBeRead() {
        ClientReader reader = new ClientReader(PairRegistry.DEFAULT);
        List<ClientRecord> all = StartingClients.all();
        List<ClientRecord> changes = reader.changes(sample.get("changes").get("request").toString()
                .getBytes(StandardCharsets.UTF_8), id -> all.get(id - 1));
        assertEquals(List.of(), reader.problems());
        assertEquals(4, changes.getFirst().general.markupTicks);
        assertTrue(changes.getFirst().hasOwn(1));
    }

    @Test
    void findsByNameOrIdAndShowsTheFirstFifty() {
        ClientRecord[] all = StartingClients.all().toArray(ClientRecord[]::new);
        all[4_998].name("Bank of 42");
        assertFound(all, "", 5_000, 1, 50);
        assertFound(all, " PLATINUM ", 100, 1, 50);
        assertFound(all, "platinum client 10", 3, 101, 3);
        assertFound(all, "5000", 1, 5_000, 1);
        assertFound(all, "bank", 1, 4_999, 1);
        assertFound(all, "4999", 1, 4_999, 1);
        assertFound(all, "nobody", 0, 0, 0);
        FoundClients byId = FoundClients.byText(all, "42", PairRegistry.DEFAULT);
        assertEquals(42, byId.clients().getFirst().id(), "also those with 42 in their name");
        assertEquals(28, byId.pairs().size());
    }

    private static void assertFound(ClientRecord[] all, String text, int matched, int first, int shown) {
        FoundClients found = FoundClients.byText(all, text, PairRegistry.DEFAULT);
        assertEquals(5_000, found.total());
        assertEquals(matched, found.matched(), text);
        assertEquals(shown, found.clients().size());
        if (shown > 0) {
            assertEquals(first, found.clients().getFirst().id());
        }
    }
}
