package org.starquake.rfqload;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.starquake.FreePort;

import java.net.DatagramSocket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/** Longer than the 30 s after which a run that gets no connection ends by itself and says what is missing. */
@Timeout(60)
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

    /** Its requests would arrive and its answers never, so without a word the run would only say "not connected". */
    @Test
    void anEchoThatCannotAnswerEndsTheRunAtOnceAndSaysWhy() throws Exception {
        try (DatagramSocket taken = new DatagramSocket(FreePort.udp());
             RfqLoad load = new RfqLoad(LoadOptions.parse("echo=1", "clients=100", "connections=2", "rate=100"),
                     List.of(FreePort.udp(), taken.getLocalPort()).iterator()::next)) {
            long started = System.nanoTime();
            String why = assertThrows(IllegalStateException.class, () -> load.run(result -> { }, line -> { })).getMessage();
            assertTrue(why.contains("Address already in use"), why);
            assertTrue(System.nanoTime() - started < 10_000_000_000L, "that took too long");
        }
    }

    @Test
    void aRunThatWasToCheckPricesAndCheckedNoneIsNotRight() throws Exception {
        List<PhaseResult> results = new ArrayList<>();
        List<String> lines = new ArrayList<>();
        try (PlayedMarket market = new PlayedMarket(100, 1_000, 0);
             RfqLoad load = new RfqLoad(LoadOptions.parse("echo=1", "clients=100", "connections=2", "rate=100", "seconds=1",
                     "warmup=0", "checkOneIn=1000000", "quotesFrom=" + market.quotesFrom(),
                     "clientsFrom=" + market.clientsFrom()))) {
            assertFalse(load.run(results::add, lines::add));
        }
        assertTrue(lines.getLast().contains("not one price could be checked"), lines.toString());
        // The phase by itself had nothing to check, and says so.
        PhaseResult phase = results.getFirst();
        assertTrue(phase.isRight(), phase.summary());
        assertTrue(phase.summary().contains("prices: 0 right, 0 wrong"), phase.summary());
    }

    @Test
    void stoppedBySigtermItLeavesNoSharedMemoryBehind() throws Exception {
        Path proc = Path.of("/proc/self/maps");
        assumeTrue(Files.exists(proc), "needs Linux");
        Process child = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-Xmx256m", "--add-opens", "java.base/sun.nio.ch=ALL-UNNAMED", "-cp", System.getProperty("java.class.path"),
                RfqLoadMain.class.getName(), "echo=1", "rate=500", "connections=2", "clients=500", "warmup=20")
                .redirectError(ProcessBuilder.Redirect.DISCARD).start();
        try {
            // Its first line comes after a second of load.
            assertTrue(child.inputReader().readLine().startsWith("warmup"));
            Set<Path> directories = Files.readAllLines(Path.of("/proc/" + child.pid() + "/maps")).stream()
                    .filter(line -> line.contains("/aeron-") && line.contains("/cnc.dat"))
                    .map(line -> Path.of(line.substring(line.indexOf('/'))).getParent()).collect(Collectors.toSet());
            assertEquals(2, directories.size(), "its own driver and the echo's");
            child.destroy();
            child.waitFor();
            assertTrue(directories.stream().noneMatch(Files::exists), "left behind: " + directories);
        } finally {
            child.destroyForcibly();
        }
    }

    @Test
    void argumentsThatMakeNoSenseAreRefused() throws Exception {
        for (String wrong : new String[]{"rate", "rat=5", "scenario=chaos", "seconds=0", "requests=a", "quotesFrom=x",
                "rate=many", "warmup=-1", "connections=0", "clients=4", "maxInFlight=0", "timeoutMillis=0", "heavyClient=5001",
                "rate=250000"}) {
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
