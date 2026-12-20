package org.starquake.control;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.aeron.Aeron;
import io.aeron.CommonContext;
import io.aeron.Publication;
import io.aeron.Subscription;
import io.aeron.driver.MediaDriver;
import io.aeron.driver.ThreadingMode;
import io.aeron.logbuffer.FragmentHandler;
import org.agrona.CloseHelper;
import org.agrona.concurrent.UnsafeBuffer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.starquake.codec.DecodeResult;
import org.starquake.config.ClientListDigest;
import org.starquake.config.ClientListState;
import org.starquake.config.ClientListStateCodec;
import org.starquake.config.ClientRecord;
import org.starquake.config.ClientRecordCodec;
import org.starquake.config.ClientStreams;
import org.starquake.refdata.PairRegistry;
import org.starquake.web.LatestSnapshot;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.function.IntPredicate;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.starquake.control.ClientRequests.withSkew;

/** What the RFQ instances hear about clients, over real Aeron, one step at a time on a clock of our own. */
// On a thread of its own, or a loop that waits for what never comes would not be stopped.
@Timeout(value = 20, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class ClientAgentTest {
    private static final int WINDOW = 16 * 1024;
    private static final int CLIENTS = StartingClients.COUNT;

    @TempDir
    private Path directory;

    private final LatestSnapshot events = new LatestSnapshot();
    private MediaDriver driver;
    private Aeron aeron;
    private ClientStore store;
    private Publication records;
    private Subscription reports;
    private Publication toService;
    private ClientAgent agent;
    private long now;
    private long time = 1_797_678_000_000L;

    @BeforeEach
    void start() throws IOException {
        driver = MediaDriver.launch(new MediaDriver.Context()
                .aeronDirectoryName(CommonContext.generateRandomDirName())
                .threadingMode(ThreadingMode.SHARED)
                // So small that some 130 clients fill it when nobody reads.
                .ipcTermBufferLength(64 * 1024)
                .ipcPublicationTermWindowLength(WINDOW)
                .dirDeleteOnShutdown(true));
        aeron = Aeron.connect(new Aeron.Context().aeronDirectoryName(driver.aeronDirectoryName()));
        records = aeron.addPublication("aeron:ipc", ClientStreams.RECORDS_STREAM_ID);
        reports = aeron.addSubscription("aeron:ipc", ClientStreams.INSTANCES_STREAM_ID);
        toService = aeron.addPublication("aeron:ipc", ClientStreams.INSTANCES_STREAM_ID);
        startService();
    }

    private void startService() throws IOException {
        store = ClientStore.open(directory, PairRegistry.DEFAULT, () -> time);
        agent = new ClientAgent(store, records, reports, events, () -> now, () -> time);
    }

    @AfterEach
    void stop() {
        CloseHelper.closeAll(aeron, driver);
    }

    /** Does what an RFQ instance does with the stream, and checks at each state that it has just that. */
    private final class Instance {
        private final Subscription subscription;
        private final ClientRecordCodec codec = new ClientRecordCodec();
        private final ClientListStateCodec stateCodec = new ClientListStateCodec();
        private final Map<Integer, ClientRecord> clients = new HashMap<>();
        private final ClientListDigest digest = new ClientListDigest();
        private final List<ClientRecord> heard = new ArrayList<>();
        private final List<Long> stateTimes = new ArrayList<>();
        /** The messages that never arrive, by client. */
        private IntPredicate lost = id -> false;
        private boolean ready;

        private Instance() {
            subscription = aeron.addSubscription("aeron:ipc", ClientStreams.RECORDS_STREAM_ID);
            while (!subscription.isConnected() || !records.isConnected()) {
                Thread.onSpinWait();
            }
        }

        private int read(int most) {
            FragmentHandler handler = (buffer, offset, length, header) -> {
                ClientRecord client = new ClientRecord();
                DecodeResult result = codec.decode(buffer, offset, length, client);
                if (result == DecodeResult.OK) {
                    onRecord(client);
                } else {
                    assertEquals(DecodeResult.WRONG_TEMPLATE, result);
                    ClientListState state = new ClientListState();
                    assertEquals(DecodeResult.OK, stateCodec.decode(buffer, offset, length, state));
                    onState(state);
                }
            };
            return subscription.poll(handler, most);
        }

        private void onRecord(ClientRecord client) {
            if (lost.test(client.clientId)) {
                return;
            }
            heard.add(client);
            ClientRecord old = clients.get(client.clientId);
            if (old == null || client.revision > old.revision) {
                digest.onRecord(client.clientId, old == null ? 0 : old.revision, client.revision);
                clients.put(client.clientId, client);
            }
        }

        private void onState(ClientListState state) {
            stateTimes.add(now);
            assertEquals(ClientListState.CONTROL_SERVICE, state.instanceId);
            assertEquals(CLIENTS, state.clientCount, "a part of the list must never look like all of it");
            ready |= state.clientCount == digest.clientCount() && state.digest == digest.value();
        }

        private boolean hasWhatTheStateSays() {
            return ready;
        }

        private void report(int id) {
            ClientListState state = new ClientListState();
            state.instanceId = id;
            state.clientCount = digest.clientCount();
            state.digest = digest.value();
            state.ready = ready;
            send(state);
        }
    }

    private void send(ClientListState state) {
        UnsafeBuffer buffer = new UnsafeBuffer(new byte[ClientListStateCodec.ENCODED_LENGTH]);
        new ClientListStateCodec().encode(state, buffer, 0);
        while (toService.offer(buffer) < 0) {
            Thread.onSpinWait();
        }
    }

    /** Time goes on by a millisecond a step, as when the thread sleeps. */
    private void run(long millis, Instance... instances) {
        for (long i = 0; i < millis; i++) {
            advance(1);
            agent.doWork();
            readAll(instances);
            // Our clock runs faster than the driver, which has to see first that there is room again.
            while (records.isConnected() && records.availableWindow() < WINDOW / 2) {
                readAll(instances);
                Thread.onSpinWait();
            }
        }
    }

    private static void readAll(Instance... instances) {
        for (Instance instance : instances) {
            while (instance.read(100) > 0) {
                Thread.onSpinWait();
            }
        }
    }

    private void advance(long millis) {
        now += TimeUnit.MILLISECONDS.toNanos(millis);
        time += millis;
    }

    @Test
    void theWholeListGoesOutEvenlyOverFiveSecondsAndThenAgain() {
        Instance instance = new Instance();
        for (int round = 1; round <= 2; round++) {
            Set<Integer> ids = new HashSet<>();
            for (int i = 0; i < 50; i++) {
                instance.heard.clear();
                run(100, instance);
                int most = ClientSender.REPEATS_AT_ONCE;
                assertTrue(Math.abs(instance.heard.size() - 100) <= most, i + ": " + instance.heard.size());
                instance.heard.forEach(client -> ids.add(client.clientId));
            }
            assertEquals(CLIENTS, ids.size(), "round " + round);
        }
    }

    @Test
    void aLongPauseIsNotMadeUpForInABurst() {
        Instance instance = new Instance();
        run(100, instance);
        instance.heard.clear();
        advance(60_000);
        agent.doWork();
        readAll(instance);
        assertEquals(ClientSender.REPEATS_AT_ONCE, instance.heard.size());
        instance.heard.clear();
        run(1_000, instance);
        assertTrue(instance.heard.size() <= 1_000, "then it goes on as before: " + instance.heard.size());
    }

    @Test
    void nobodyIsToldThatAPartIsAllOfIt() {
        Instance first = new Instance();
        run(4_900, first);
        assertEquals(List.of(), first.stateTimes);
        run(200, first);
        assertTrue(first.hasWhatTheStateSays(), "at once after the last client");

        // It hears states from the start, but they do not match until it has heard a round too.
        Instance late = new Instance();
        run(4_800, first, late);
        assertTrue(late.stateTimes.size() >= 4, "once a second: " + late.stateTimes.size());
        assertFalse(late.hasWhatTheStateSays());
        run(1_300, first, late);
        assertTrue(late.hasWhatTheStateSays());
    }

    @Test
    void aChangeInTheFirstRoundIsInTheFirstState() throws IOException {
        Instance instance = new Instance();
        run(2_500, instance);
        instance.heard.clear();
        // One that has gone out already, one that has not, and one that changes twice.
        store.change(List.of(withSkew(store, 10, 5), withSkew(store, 4_900, 6)));
        store.change(List.of(withSkew(store, 4_900, 7)));
        agent.doWork();
        readAll(instance);
        assertEquals(List.of(10, 4_900), instance.heard.stream().map(client -> client.clientId).toList(), "at once");
        assertEquals(7, instance.clients.get(4_900).general.skewTicks, "only the newest is worth sending");
        assertEquals(List.of(), instance.stateTimes);

        run(2_600, instance);
        assertTrue(instance.hasWhatTheStateSays());
        assertEquals(1, instance.stateTimes.size());
    }

    /** What waits has not been sent, and whoever was told of it could never be ready. */
    @Test
    void theStateLeavesOutWhatStillWaits() throws IOException {
        Instance instance = new Instance();
        run(5_100, instance);
        assertTrue(instance.hasWhatTheStateSays());
        long last = instance.stateTimes.getLast();
        while (now < last + ClientSender.STATE_INTERVAL_NANOS - TimeUnit.MILLISECONDS.toNanos(1)) {
            run(1, instance);
        }
        instance.ready = false;
        int states = instance.stateTimes.size();
        // More than go out in one call, just when the state is due.
        store.change(withSkew(store, IntStream.rangeClosed(1, 400), 9));
        run(1, instance);
        assertEquals(states + 1, instance.stateTimes.size());
        assertTrue(instance.clients.get(1).general.skewTicks == 9 && instance.clients.get(400).general.skewTicks == 0);
        assertTrue(instance.hasWhatTheStateSays());

        run(60, instance);
        assertEquals(9, instance.clients.get(400).general.skewTicks, "400 take some 40 ms");
    }

    /** Whatever happens, an instance that misses nothing has at each state just what that says. */
    @Test
    void everyStateIsThatOfTheRecordsBeforeIt() throws IOException {
        Instance instance = new Instance();
        Random random = new Random(30);
        run(5_100, instance);
        int states = 0;
        while (states < 30) {
            advance(random.nextInt(60));
            if (random.nextInt(8) == 0) {
                int first = 1 + random.nextInt(CLIENTS - 200);
                store.change(withSkew(store, IntStream.range(first, first + 1 + random.nextInt(200)),
                        random.nextInt(100)));
            }
            agent.doWork();
            // Often not at all or not everything, so that the sender is pushed back.
            for (int left = random.nextInt(4) == 0 ? 200 : random.nextInt(20); left > 0; left--) {
                int before = instance.stateTimes.size();
                instance.ready = false;
                instance.read(1);
                if (instance.stateTimes.size() > before) {
                    assertTrue(instance.hasWhatTheStateSays());
                    states++;
                }
            }
        }
    }

    @Test
    void aLostMessageIsMadeGoodByTheNextRound() throws Exception {
        Instance instance = new Instance();
        run(5_100, instance);
        store.change(List.of(withSkew(store, 77, 9)));
        long revision = store.client(77).revision;
        instance.lost = id -> id == 77;
        run(10, instance);
        instance.lost = id -> false;
        instance.report(1);
        run(1_100, instance);
        assertEquals("false " + (revision - 5_100), state(1), "it still has all that was there before");

        run(5_000, instance);
        instance.report(1);
        run(1_100, instance);
        assertEquals(9, instance.clients.get(77).general.skewTicks);
        assertEquals("true " + revision, state(1));
    }

    @Test
    void aRestartGetsAnInstanceThatKeptRunningUpToDate() throws Exception {
        Instance instance = new Instance();
        run(5_100, instance);
        store.change(List.of(withSkew(store, 5, 9)));
        run(10, instance);
        instance.report(1);
        run(1_000, instance);
        assertTrue(state(1).startsWith("true"));

        startService();
        instance.ready = false;
        instance.stateTimes.clear();
        run(1, instance);
        instance.report(1);
        run(1_100, instance);
        assertEquals("false null", state(1), "it has none of the new revisions yet");
        assertEquals(List.of(), instance.stateTimes);

        run(4_200, instance);
        assertTrue(instance.hasWhatTheStateSays());
        instance.report(1);
        run(1_000, instance);
        assertEquals("true " + store.client(5).revision, state(1));
        assertEquals(9, instance.clients.get(5).general.skewTicks);
    }

    /** With changes all the time, the newest is never there yet. So it also says how far each has come. */
    @Test
    void saysUpToWhichChangeAnInstanceHasEverything() throws Exception {
        Instance instance = new Instance();
        run(5_100, instance);
        store.change(List.of(withSkew(store, 5, 1)));
        long seen = store.client(5).revision;
        run(5, instance);
        instance.report(2);
        run(5, instance);
        store.change(List.of(withSkew(store, 6, 1)));
        run(1_000, instance);

        assertEquals("false " + seen, state(2));
        JsonNode event = event();
        assertEquals(store.client(6).revision, event.get("revision").longValue());
        assertEquals(CLIENTS, event.get("clientCount").intValue());
    }

    @Test
    void anInstanceThatIsSilentOrStartsAnewIsNotLive() throws Exception {
        Instance instance = new Instance();
        run(5_100, instance);
        instance.report(1);
        instance.report(2);
        run(1_000, instance);
        assertTrue(state(1).startsWith("true") && state(2).startsWith("true"));

        ClientListState empty = new ClientListState();
        empty.instanceId = 2;
        send(empty);
        run(3_100, instance);
        assertTrue(state(1).startsWith("false " + store.client(1).revision), state(1));
        assertEquals("false null", state(2));
        JsonNode silent = event().get("instances").get(0);
        assertTrue(silent.get("ageMillis").longValue() > 3_000);
        assertTrue(silent.get("ready").booleanValue(), "as it last said");
    }

    @Test
    void madeUpInstancesDoNotFillTheMemory() throws Exception {
        ClientListState state = new ClientListState();
        for (int id = -1; id <= 2 * RfqInstances.MAX_INSTANCES; id++) {
            state.instanceId = id;
            send(state);
        }
        while (!reports.isConnected() || reports.imageAtIndex(0).position() < toService.position()) {
            run(1);
        }
        run(1_000);
        assertEquals(RfqInstances.MAX_INSTANCES, event().get("instances").size());
        assertEquals(1, event().get("instances").get(0).get("instance").intValue());
    }

    /** Whether it is live, and up to which revision. */
    private String state(int instance) throws Exception {
        for (JsonNode each : event().get("instances")) {
            if (each.get("instance").intValue() == instance) {
                return each.get("live").asText() + " " + each.get("revision").asText();
            }
        }
        return "not heard";
    }

    private JsonNode event() throws Exception {
        return new ObjectMapper().readTree(events.awaitAfter(0).json());
    }
}
