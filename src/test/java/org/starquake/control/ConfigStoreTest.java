package org.starquake.control;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.starquake.config.ConfigProblem;
import org.starquake.config.Configs;
import org.starquake.config.TierConfig;
import org.starquake.refdata.ClientTier;
import org.starquake.refdata.PairRegistry;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Arrays;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ConfigStoreTest {
    private static final long START = 1_797_678_000_000L;
    private static final PairRegistry PAIRS = new PairRegistry(List.of("EURUSD", "EURGBP"));

    @TempDir
    private Path directory;
    private long time = START;

    @Test
    void startsWithTheStandardSettings() throws IOException {
        ConfigStore store = ConfigStore.open(directory, PairRegistry.DEFAULT, () -> time);

        assertEquals(28 * ClientTier.COUNT, store.cells().length);
        for (TierConfig cell : store.cells()) {
            assertEquals(ConfigProblem.NONE, cell.check());
            assertTrue(cell.enabled);
            assertEquals(START, cell.revision);
            assertEquals(25_000_000, cell.maxVolume);
            assertSame(cell, cell(store, cell.pairId, cell.tierId));
        }
        assertArrayEquals(new int[]{2, 3, 5, 8}, cell(store, 1, 2).markupTicks);
        assertEquals(5, cell(store, 1, 2).minSpreadTicks);
        assertArrayEquals(new int[]{4, 6, 10, 16}, cell(store, 8, 2).markupTicks, "EURGBP is wider");
        assertEquals(10, cell(store, 8, 2).minSpreadTicks);
        TierConfig house = cell(store, 8, 0);
        assertArrayEquals(new int[4], house.markupTicks);
        assertEquals(List.of(0, 5_000, 250_000, 0, 0), List.of(house.minSpreadTicks, house.maxSpreadTicks,
                house.intervalMicros, house.breakoutMilliBps, house.breakoutFloorMicros));
    }

    @Test
    void givesEveryChangedCellTheSameHigherRevision() throws IOException {
        ConfigStore store = open();
        TierConfig[] before = store.cells();

        ConfigStore.Outcome outcome =
                store.change(List.of(Configs.config(1, 1, START, 3), Configs.config(2, 4, START, 4)));

        assertEquals(new ConfigStore.Outcome(START + 1, List.of()), outcome, "the clock has not moved");
        assertEquals(3, cell(store, 1, 1).skewTicks);
        assertEquals(START + 1, cell(store, 1, 1).revision);
        assertEquals(START + 1, cell(store, 2, 4).revision);
        assertEquals(START, cell(store, 1, 2).revision);
        assertEquals(0, before[ConfigStore.index(1, 1)].skewTicks, "whoever still reads the old values keeps them");

        time += 5_000;
        assertEquals(time, store.change(List.of(Configs.config(1, 1, START + 1, 5))).revision());
        time -= 60_000;
        assertEquals(START + 5_001, store.change(List.of(Configs.config(1, 2, START, 5))).revision(),
                "the clock was put back");
    }

    @Test
    void changesNothingIfOneCellHasMoved() throws IOException {
        ConfigStore store = open();
        store.change(List.of(Configs.config(1, 1, START, 3)));
        TierConfig[] before = store.cells();
        String savedBefore = Files.readString(directory.resolve("config.json"));

        ConfigStore.Outcome outcome =
                store.change(List.of(Configs.config(1, 2, START, 9), Configs.config(1, 1, START, 9)));

        assertEquals(List.of(new ConfigStore.Conflict("EURUSD", 1, START + 1)), outcome.conflicts());
        assertSame(before, store.cells());
        assertEquals(savedBefore, Files.readString(directory.resolve("config.json")));
        assertEquals(1, Files.readAllLines(directory.resolve("audit.jsonl")).size());
    }

    @Test
    void aRestartKeepsTheSettingsUnderNewRevisions() throws IOException {
        open().change(List.of(Configs.config(2, 3, START, -7)));
        time -= 10_000;

        ConfigStore store = open();

        assertEquals(-7, cell(store, 2, 3).skewTicks);
        for (TierConfig cell : store.cells()) {
            assertEquals(START + 2, cell.revision, "one more than the highest saved, as the clock was put back");
        }
        assertEquals(START + 3, store.change(List.of(Configs.config(1, 3, START + 2, 1))).revision());
        time += 60_000;
        assertEquals(time, cell(open(), 1, 3).revision);
        time -= 60_000;
        assertEquals(START + 50_001, cell(open(), 1, 3).revision, "the new ones were saved at the start");
    }

    @Test
    void revisionsKeepRisingWhenTheStateIsLost() throws IOException {
        ConfigStore.Outcome last = open().change(List.of(Configs.config(1, 1, START, 3)));
        Files.delete(directory.resolve("config.json"));
        time += 1_000;

        for (TierConfig cell : open().cells()) {
            assertTrue(cell.revision > last.revision());
        }
    }

    @Test
    void aPairAddedSinceGetsTheStandardSettings() throws IOException {
        open().change(List.of(Configs.config(1, 1, START, 3)));
        PairRegistry more = new PairRegistry(List.of("GBPCHF", "EURGBP", "EURUSD"));

        ConfigStore store = ConfigStore.open(directory, more, () -> time);

        assertEquals(3, cell(store, 3, 1).skewTicks, "found by name, though its id has changed");
        assertEquals(50, cell(store, 1, 4).minSpreadTicks);
        assertTrue(cell(store, 1, 4).revision > START + 1);
    }

    @Test
    void doesNotStartOnAFileItCannotTrust() throws IOException {
        open();
        Path file = directory.resolve("config.json");
        String good = Files.readString(file);
        for (String bad : List.of("", good.substring(0, good.length() / 2),
                good.replaceFirst("\"maxSpreadTicks\" : 500", "\"maxSpreadTicks\" : 5001"),
                good.replaceFirst("\"revision\" : \\d+", "\"revision\" : 0"),
                good.replaceFirst("\"tier\" : 1", "\"tier\" : 2"),
                good.replace("EURGBP", "EURXXX"),
                good.replaceFirst("(?s)\\{\\s*\"pair\".*?\\}\\s*\\}, ", ""))) {
            assertFalse(bad.equals(good));
            Files.writeString(file, bad);
            IOException refusal = assertThrows(IOException.class, this::open, bad);
            assertTrue(refusal.getMessage().contains(file.toString()), refusal.getMessage());
            assertEquals(bad, Files.readString(file), "it is left for a person to look at");
        }
        Files.writeString(file, good);
        open();
    }

    @Test
    void theAuditHasOldAndNew() throws IOException {
        ConfigStore store = open();
        assertEquals("", Files.readString(directory.resolve("audit.jsonl")));
        store.change(List.of(Configs.config(1, 1, START, 3), Configs.config(1, 2, START, 3)));
        store.change(List.of(Configs.config(1, 1, START + 1, 4)));

        List<String> lines = Files.readAllLines(directory.resolve("audit.jsonl"));
        assertEquals(3, lines.size());
        assertEquals("""
                {"time":"2026-12-19T11:00:00Z","pair":"EURUSD","tier":1,\
                "old":{"revision":1797678000001,"enabled":true,"markupTicks":[0,0,0,4],"minSpreadTicks":2,\
                "maxSpreadTicks":500,"skewTicks":3,"intervalMicros":5000,"breakoutMilliBps":50,\
                "breakoutFloorMicros":1000,"maxVolume":25000000},\
                "new":{"revision":1797678000002,"enabled":true,"markupTicks":[0,0,0,4],"minSpreadTicks":2,\
                "maxSpreadTicks":500,"skewTicks":4,"intervalMicros":5000,"breakoutMilliBps":50,\
                "breakoutFloorMicros":1000,"maxVolume":25000000}}""", lines.get(2));
    }

    @Test
    void aHalfWrittenAuditLineDoesNotSpoilTheNext() throws IOException {
        Path audit = directory.resolve("audit.jsonl");
        open().change(List.of(Configs.config(1, 1, START, 3)));
        Files.writeString(audit, "{\"time\":\"2026-", StandardOpenOption.APPEND);

        ConfigStore store = open();
        store.change(List.of(Configs.config(1, 1, cell(store, 1, 1).revision, 4)));

        List<String> lines = Files.readAllLines(audit);
        assertEquals(3, lines.size(), lines.toString());
        assertEquals("{\"time\":\"2026-", lines.get(1));
        assertTrue(lines.get(2).startsWith("{\"time\":\"2026-12-19T") && lines.get(2).endsWith("}}"), lines.get(2));
    }

    @Test
    void onlyOneServiceMayUseADirectory() throws IOException {
        Path state = directory.resolve("new");
        try (FileChannel lock = ControlMain.lock(state)) {
            assertTrue(lock.isOpen());
            assertThrows(IOException.class, () -> ControlMain.lock(state));
        }
        ControlMain.lock(state).close();
    }

    @Test
    void aChangeThatCannotBeSavedDoesNotHappen() throws IOException {
        ConfigStore store = open();
        store.change(List.of(Configs.config(1, 1, START, 3)));
        TierConfig[] before = store.cells();
        Path file = directory.resolve("config.json");
        // A directory that is not empty cannot be replaced by a file.
        Files.delete(file);
        Files.createDirectories(file.resolve("in the way"));

        assertThrows(IOException.class, () -> store.change(List.of(Configs.config(1, 1, START + 1, 4))));

        assertSame(before, store.cells());
        assertEquals(1, Files.readAllLines(directory.resolve("audit.jsonl")).size());
    }

    private ConfigStore open() throws IOException {
        return ConfigStore.open(directory, PAIRS, () -> time);
    }

    private static TierConfig cell(ConfigStore store, int pairId, int tierId) {
        return Arrays.asList(store.cells()).get(ConfigStore.index(pairId, tierId));
    }
}
