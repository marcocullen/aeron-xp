package org.starquake.control;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.starquake.config.ClientRecord;
import org.starquake.config.OverlayProblem;
import org.starquake.refdata.ClientTier;
import org.starquake.refdata.PairRegistry;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;
import static org.starquake.control.ClientRequests.withSkew;

class ClientStoreTest {
    private static final long START = 1_797_678_000_000L;

    @TempDir
    private Path directory;
    private long time = START;

    @Test
    void makesUpTheSameClientsEveryTime() throws IOException {
        ClientStore store = open();

        ClientRecord[] clients = store.clients();
        assertEquals(5_000, clients.length);
        int[] ofTier = new int[ClientTier.COUNT];
        for (int i = 0; i < clients.length; i++) {
            ClientRecord client = clients[i];
            assertEquals(i + 1, client.clientId);
            assertEquals(OverlayProblem.NONE, client.check());
            assertEquals(START, client.revision);
            assertTrue(client.general.enabled);
            assertEquals(List.of(0, 0, 1, 25_000_000L), List.of(client.general.markupTicks, client.general.skewTicks,
                    client.general.minSpreadTicks, client.general.maxAmount));
            assertEquals(new int[]{0, 1_000, 500, 100, 50}[client.tierId], client.maxRequestsPerSecond);
            ofTier[client.tierId]++;
        }
        assertEquals("[0, 100, 400, 1500, 3000]", Arrays.toString(ofTier));
        for (int id = 1; id <= 4; id++) {
            assertEquals(id, store.client(id).tierId);
        }
        assertEquals("Silver client 3", store.client(3).name());
        assertNull(store.client(5_001));
        assertNull(store.client(0));

        Files.delete(directory.resolve("clients.json"));
        ClientRecord[] again = open().clients();
        for (int i = 0; i < clients.length; i++) {
            assertEquals(describe(clients[i]), describe(again[i]));
        }
    }

    @Test
    void givesEveryChangedClientTheSameHigherRevision() throws IOException {
        ClientStore store = open();
        ClientRecord[] before = store.clients();

        ClientStore.Outcome outcome = store.change(List.of(withSkew(store, 1, 3), withSkew(store, 5_000, 4)));

        assertEquals(new ClientStore.Outcome(START + 1, List.of()), outcome, "the clock has not moved");
        assertEquals(3, store.client(1).general.skewTicks);
        assertEquals(START + 1, store.client(1).revision);
        assertEquals(START + 1, store.client(5_000).revision);
        assertEquals(START, store.client(2).revision);
        assertEquals(0, before[0].general.skewTicks, "whoever still reads the old values keeps them");

        time += 5_000;
        assertEquals(time, store.change(List.of(withSkew(store, 1, 5))).revision());
        time -= 60_000;
        assertEquals(START + 5_001, store.change(List.of(withSkew(store, 2, 5))).revision(), "the clock was put back");
    }

    @Test
    void changesNothingIfOneClientHasMoved() throws IOException {
        ClientStore store = open();
        ClientRecord old = withSkew(store, 1, 9);
        store.change(List.of(withSkew(store, 1, 3)));
        ClientRecord[] before = store.clients();
        List<String> savedBefore = saved();

        ClientStore.Outcome outcome = store.change(List.of(withSkew(store, 2, 9), old));

        assertEquals(List.of(new ClientStore.Conflict(1, START + 1)), outcome.conflicts());
        assertSame(before, store.clients());
        assertEquals(savedBefore, saved());
    }

    /** A stop writes the list, a crash leaves it to the log. Either way everything is there. */
    @Test
    void aRestartKeepsEverythingUnderNewRevisions() throws IOException {
        ClientStore store = open();
        ClientRecord change = withSkew(store, 3, -7);
        change.maxRequestsPerSecond = 77;
        change.own(28).copyFrom(change.general);
        change.own(28).enabled = false;
        store.change(List.of(change));
        store.change(List.of(withSkew(store, 3, -8), withSkew(store, 4_000, 8)));
        String expected = describe(store.client(3)) + describe(store.client(4_000));
        time -= 10_000;

        store = open();
        assertEquals(expected, describe(store.client(3)) + describe(store.client(4_000)), "after a crash");
        assertTrue(store.client(3).hasOwn(28));
        for (long revision : ClientRequests.revisions(store)) {
            assertEquals(START + 3, revision, "one more than the highest saved, as the clock was put back");
        }

        store.change(List.of(withSkew(store, 5, 1)));
        store.close();
        assertEquals(0, Files.size(directory.resolve("clients-changes.jsonl")));
        assertTrue(Files.readString(directory.resolve("clients.json")).contains("\"id\":5,\"name\":\"Bronze client 5\","
                + "\"tier\":4,\"revision\":" + (START + 4)), "now it is all in one file");
        store = open();
        assertEquals(expected, describe(store.client(3)) + describe(store.client(4_000)), "after a stop");
        assertEquals(1, store.client(5).general.skewTicks);
        assertEquals(START + 5, store.client(5).revision);
    }

    @Test
    void aRepairedListCountsAndGetsANewRevision() throws IOException {
        open().close();
        Path list = directory.resolve("clients.json");
        Files.writeString(list, Files.readString(list).replaceFirst("Gold client 2", "Über & <b>Söhne</b>")
                .replaceFirst("\"skewTicks\":0", "\"skewTicks\":42"));
        ClientStore store = open();
        assertEquals(42, store.client(1).general.skewTicks);
        assertEquals("Über & <b>Söhne</b>", store.client(2).name());
        assertEquals(START + 1, store.client(1).revision);
    }

    /** The service may stop between the moment it replaces the list and the moment it empties the log. */
    @Test
    void changesThatAreInTheListAlreadyAreNotMadeTwice() throws IOException {
        ClientStore store = open();
        store.change(List.of(withSkew(store, 1, 3)));
        Path log = directory.resolve("clients-changes.jsonl");
        String changes = Files.readString(log);
        store.close();
        Files.writeString(log, changes);

        assertEquals(3, open().client(1).general.skewTicks);
        assertEquals(1, audit().size());
    }

    @Test
    void aLineCutShortByACrashWasNeverTaken() throws IOException {
        ClientStore store = open();
        store.change(List.of(withSkew(store, 1, 3)));
        store.change(List.of(withSkew(store, 1, 4)));
        Path log = directory.resolve("clients-changes.jsonl");
        String changes = Files.readString(log);
        Files.writeString(log, changes.substring(0, changes.length() - 1));

        store = open();
        assertEquals(3, store.client(1).general.skewTicks);
        store.change(List.of(withSkew(store, 1, 5)));
        assertEquals(5, open().client(1).general.skewTicks, "and it does not spoil the next one");
    }

    @Test
    void doesNotStartOnFilesItCannotTrust() throws IOException {
        ClientStore store = open();
        Path list = directory.resolve("clients.json");
        String older = Files.readString(list);
        store.change(List.of(withSkew(store, 1, 3)));
        store.close();
        store = open();
        store.change(List.of(withSkew(store, 1, 4)));
        Path log = directory.resolve("clients-changes.jsonl");
        String goodList = Files.readString(list);
        String goodLog = Files.readString(log);

        for (String bad : List.of("", goodList.substring(0, goodList.length() / 2),
                goodList.replaceFirst("\"maxRequestsPerSecond\":1000", "\"maxRequestsPerSecond\":0"),
                goodList.replaceFirst("\"revision\":\\d+", "\"revision\":0"),
                goodList.replaceFirst("\"id\":2", "\"id\":1"), goodList.replaceFirst("\"id\":2", "\"id\":0"),
                goodList.replaceFirst("\"tier\":1", "\"tier\":0"),
                goodList.replaceFirst("Gold client 2", "x".repeat(65)))) {
            assertNotEquals(goodList, bad);
            assertRefuses(list, bad, goodList);
        }
        assertRefuses(log, goodLog.replace("\"skewTicks\":4", "\"skewTicks\":400"), goodLog);
        assertRefuses(log, "nonsense\n" + goodLog, goodLog);

        // Only one of the two was restored.
        Files.writeString(list, older);
        assertTrue(assertThrows(IOException.class, this::open).getMessage().contains("not from the same time"));
        Files.delete(list);
        assertThrows(IOException.class, this::open);
        Files.writeString(list, goodList);
        assertEquals(4, open().client(1).general.skewTicks);
    }

    private void assertRefuses(Path file, String bad, String good) throws IOException {
        Files.writeString(file, bad);
        IOException refusal = assertThrows(IOException.class, this::open);
        assertTrue(refusal.getMessage().contains(file.toString()), refusal.getMessage());
        assertEquals(bad, Files.readString(file), "it is left for a person to look at");
        Files.writeString(file, good);
    }

    @Test
    void theAuditHasOldAndNewForEachClient() throws IOException {
        ClientStore store = open();
        store.change(List.of(withSkew(store, 1, 3), withSkew(store, 2, 3)));
        ClientRecord change = withSkew(store, 1, 4);
        change.own(1).copyFrom(change.general);
        store.change(List.of(change));

        assertEquals(3, audit().size());
        assertEquals("""
                {"time":"2026-12-19T11:00:00Z","id":1,"name":"Platinum client 1",\
                "old":{"revision":1797678000001,"maxRequestsPerSecond":1000,"general":{"enabled":true,"markupTicks":0,\
                "skewTicks":3,"minSpreadTicks":1,"maxAmount":25000000},"pairs":{}},\
                "new":{"revision":1797678000002,"maxRequestsPerSecond":1000,"general":{"enabled":true,"markupTicks":0,\
                "skewTicks":4,"minSpreadTicks":1,"maxAmount":25000000},"pairs":{"EURUSD":{"enabled":true,\
                "markupTicks":0,"skewTicks":4,"minSpreadTicks":1,"maxAmount":25000000}}}}""", audit().get(2));
    }

    /** Only the log waits for the disk, so a power cut can take the audit's last lines. */
    @Test
    void theAuditIsMadeGoodAfterAPowerCut() throws IOException {
        ClientStore store = open();
        for (int skew = 1; skew <= 3; skew++) {
            store.change(List.of(withSkew(store, 1, skew), withSkew(store, 2, skew)));
        }
        List<String> whole = audit();
        Path audit = directory.resolve("clients-audit.jsonl");
        Files.writeString(audit, String.join("\n", whole.subList(0, 3)) + "\n" + whole.get(3).substring(0, 40));

        open();

        List<String> repaired = audit();
        repaired.remove(whole.get(3).substring(0, 40));
        assertEquals(whole, repaired);
    }

    @Test
    void aChangeThatCannotBeAuditedDoesNotHappen() throws IOException {
        Path full = Path.of("/dev/full");
        assumeTrue(Files.exists(full), "Only Linux has a file that is always full");
        ClientStore store = open();
        store.change(List.of(withSkew(store, 1, 3)));
        Path audit = directory.resolve("clients-audit.jsonl");
        Path kept = directory.resolve("kept");
        Files.move(audit, kept);
        Files.createSymbolicLink(audit, full);

        assertThrows(IOException.class, () -> store.change(List.of(withSkew(store, 1, 4))));

        Files.delete(audit);
        Files.move(kept, audit);
        assertEquals(3, store.client(1).general.skewTicks);
        assertEquals(3, open().client(1).general.skewTicks);
        assertEquals(1, audit().size());
    }

    @Test
    void aChangeThatCannotBeSavedDoesNotHappen() throws IOException {
        ClientStore store = open();
        store.change(List.of(withSkew(store, 1, 3)));
        ClientRecord[] before = store.clients();
        int audited = audit().size();
        Path log = directory.resolve("clients-changes.jsonl");
        byte[] good = Files.readAllBytes(log);
        // A directory cannot be written to, and the list cannot take the place of one either.
        Files.delete(log);
        Files.createDirectories(log.resolve("in the way"));

        assertThrows(IOException.class, () -> store.change(List.of(withSkew(store, 1, 4))));

        assertSame(before, store.clients());
        assertEquals(audited, audit().size());
        Files.delete(log.resolve("in the way"));
        Files.delete(log);
        Files.write(log, good);
        assertEquals(3, open().client(1).general.skewTicks);
    }

    /** Such as half a line of an attempt that failed. */
    @Test
    void aLogThatIsNotAsWeLeftItIsReplaced() throws IOException {
        ClientStore store = open();
        store.change(List.of(withSkew(store, 1, 3)));
        Files.writeString(directory.resolve("clients-changes.jsonl"), "{\"time\":", StandardOpenOption.APPEND);
        store.change(List.of(withSkew(store, 2, 4)));

        ClientStore after = open();
        assertEquals(3, after.client(1).general.skewTicks);
        assertEquals(4, after.client(2).general.skewTicks);
    }

    /** Many at the same time go to the disk together, and still each is taken once and in order. */
    @Test
    @Timeout(20)
    void requestsAtTheSameTimeAreEachTakenOrRefused() throws Exception {
        ClientStore store = open();
        AtomicInteger conflicts = new AtomicInteger();
        List<Future<?>> all = new ArrayList<>();
        try (ExecutorService threads = Executors.newVirtualThreadPerTaskExecutor()) {
            for (int i = 0; i < 400; i++) {
                int own = 100 + i;
                all.add(threads.submit(() -> {
                    // One of its own, and one that they all want. So nearly all have to try again.
                    while (true) {
                        ClientRecord next = new ClientRecord();
                        next.copyFrom(store.client(1));
                        next.general.skewTicks = next.general.skewTicks % 100 + 1;
                        if (store.change(List.of(withSkew(store, own, 7), next)).conflicts().isEmpty()) {
                            break;
                        }
                        conflicts.incrementAndGet();
                    }
                    return null;
                }));
            }
            for (Future<?> each : all) {
                each.get();
            }
        }
        assertEquals(100, store.client(1).general.skewTicks, "none was lost and none counted twice");
        assertTrue(IntStream.range(100, 500).allMatch(id -> store.client(id).general.skewTicks == 7));
        assertTrue(conflicts.get() > 0, "or this test shows nothing");
        assertEquals(800, audit().size());
        ClientStore after = open();
        assertEquals(100, after.client(1).general.skewTicks);
        assertFalse(IntStream.range(100, 500).anyMatch(id -> after.client(id).general.skewTicks != 7));
    }

    private ClientStore open() throws IOException {
        return ClientStore.open(directory, PairRegistry.DEFAULT, () -> time);
    }

    private List<String> audit() throws IOException {
        return new ArrayList<>(Files.readAllLines(directory.resolve("clients-audit.jsonl")));
    }

    private List<String> saved() throws IOException {
        List<String> all = audit();
        all.add(Files.readString(directory.resolve("clients.json")));
        all.add(Files.readString(directory.resolve("clients-changes.jsonl")));
        return all;
    }

    /** All but the revision. */
    private static String describe(ClientRecord client) {
        return client.clientId + client.name() + client.tierId
                + ClientValues.withoutRevision(client, PairRegistry.DEFAULT);
    }
}
