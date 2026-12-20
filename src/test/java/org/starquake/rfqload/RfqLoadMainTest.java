package org.starquake.rfqload;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@Timeout(30)
class RfqLoadMainTest {
    @Test
    void aBurstAgainstItselfGivesOneObjectForEachPhase(@TempDir Path dir) throws Exception {
        Path out = dir.resolve("figures.json");
        assertEquals(0, RfqLoadMain.run("echo=2", "scenario=burst", "rate=200", "clients=500", "connections=4",
                "seconds=1", "warmup=1", "out=" + out));
        List<String> lines = Files.readAllLines(out);
        assertEquals(3, lines.size());
        JsonNode burst = new ObjectMapper().readTree(lines.getLast());
        assertEquals("burst", burst.get("phase").asText());
        assertEquals(1_000, burst.get("due").asInt());
        assertEquals(1_000, burst.get("answers").get("QUOTED").asInt(), burst.toString());
        assertTrue(burst.get("accountedFor").asBoolean());
        assertEquals(1_000, burst.get("roundTripFromTimetableNanos").get("count").asInt());
        assertTrue(burst.get("roundTripFromTimetableNanos").get("p50").asLong()
                > burst.get("latenessNanos").get("p50").asLong());
        assertTrue(burst.get("busy").get("loadThread").asDouble() > 0);
        assertTrue(burst.get("busy").get("driverThreadWorking").asDouble() > 0);
        assertTrue(burst.get("vendorToClient").get("Platinum").get("oneAnswer").get("flightNanos").asLong() > 0);
    }

    @Test
    void argumentsThatMakeNoSenseAreRefused() throws Exception {
        for (String wrong : new String[]{"rate", "rat=5", "scenario=chaos", "seconds=0", "requests=a", "quotesFrom=x",
                "rate=many", "warmup=-1", "connections=0"}) {
            assertThrows(IllegalArgumentException.class, () -> LoadOptions.parse(wrong), wrong);
        }
        assertThrows(IllegalArgumentException.class, () -> LoadOptions.parse("rate=1", "rate=2"));
        assertEquals(1, RfqLoadMain.run("scenario=chaos"));
    }

    @Test
    void theDefaultsAreThoseOfThePlan() {
        LoadOptions options = LoadOptions.parse();
        assertEquals(5_000, options.clients());
        assertEquals(32, options.connections());
        assertEquals(2, options.instances().size());
        assertEquals(250_000_000, options.timeoutNanos());
        assertEquals(List.of("warmup", "steady"), options.phases().stream().map(Phase::name).toList());
        assertEquals(10_000, options.phases().getLast().perSecond());
        assertEquals(10_000, LoadOptions.parse("scenario=burst").phases().getLast().requests());
        assertEquals(List.of(1_000.0, 3_000.0), LoadOptions.parse("scenario=step", "rates=1000,3000", "warmup=0").phases()
                .stream().map(Phase::perSecond).toList());
    }
}
