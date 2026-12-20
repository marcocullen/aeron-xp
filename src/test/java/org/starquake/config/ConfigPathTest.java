package org.starquake.config;

import com.sun.management.ThreadMXBean;
import org.agrona.concurrent.UnsafeBuffer;
import org.agrona.concurrent.ringbuffer.OneToOneRingBuffer;
import org.agrona.concurrent.status.CountersManager;
import org.junit.jupiter.api.Test;
import org.starquake.engine.PricingCounters;

import java.io.IOException;
import java.lang.management.ManagementFactory;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** From a message to the pricing thread's map, with the two threads' steps taken in turn. */
class ConfigPathTest {
    private static final int MAX_PAIR_ID = 28;

    private final CountersManager countersManager = new CountersManager(
            new UnsafeBuffer(ByteBuffer.allocateDirect(64 * 1024)),
            new UnsafeBuffer(ByteBuffer.allocateDirect(16 * 1024)));
    private final ConfigCounters counters = new ConfigCounters(countersManager);
    private final OneToOneRingBuffer ring = ConfigPath.newRing(1024);
    private final ConfigAgent agent = new ConfigAgent(null, ring, MAX_PAIR_ID, counters);
    private final ProductConfigMap configs = new ProductConfigMap(ring, MAX_PAIR_ID);

    private final TierConfigCodec codec = new TierConfigCodec();
    private final UnsafeBuffer message = new UnsafeBuffer(new byte[256]);
    private final List<TierConfig> told = new ArrayList<>();

    @Test
    void isNothingUntilHeardAndThenUpdatedInPlace() {
        assertNull(configs.get(1, 2));
        receive(Configs.config(1, 2, 100, 3));
        assertNull(configs.get(1, 2), "the pricing thread has not taken it yet");

        assertEquals(1, configs.applyChanges(told::add));
        TierConfig config = configs.get(1, 2);
        assertEquals(3, config.skewTicks);
        assertSame(config, told.getFirst());
        assertNull(configs.get(1, 1), "another tier");
        assertNull(configs.get(2, 2), "another pair");
        assertNull(configs.get(MAX_PAIR_ID + 1, 2), "a pair that does not exist");

        receive(Configs.config(1, 2, 101, 4));
        configs.applyChanges(changed -> assertEquals(4, configs.get(1, 2).skewTicks, "told once it is in the map"));
        assertSame(config, configs.get(1, 2));
        assertEquals(101, config.revision);
        assertEquals(0, configs.applyChanges(told::add));
    }

    @Test
    void ignoresWhatIsNotNewer() {
        receive(Configs.config(1, 2, 100, 3));
        receive(Configs.config(1, 2, 100, 4));
        receive(Configs.config(1, 2, 99, 5));
        receive(Configs.config(1, 3, 0, 6));
        assertEquals(1, configs.applyChanges(told::add));

        assertEquals(3, configs.get(1, 2).skewTicks);
        assertNull(configs.get(1, 3), "0 is no revision");
        assertEquals(3, counters.notNewer.get());
        assertEquals(4, counters.received.get());
    }

    @Test
    void refusesWhatIsWrong() {
        receive(Configs.config(0, 1, 1, 0));
        receive(Configs.config(MAX_PAIR_ID + 1, 1, 1, 0));
        receive(Configs.config(1, 5, 1, 0));
        receive(Configs.config(1, 1, 1, TierConfig.MAX_SKEW_TICKS + 1));
        agent.onFragment(message, 0, 10, null);

        assertEquals(4, counters.refused.get());
        assertEquals(1, counters.malformed.get());
        assertEquals(0, configs.applyChanges(told::add));
        receive(Configs.config(1, 1, 1, 0));
        assertEquals(1, configs.applyChanges(told::add), "a refused one is not remembered");
    }

    @Test
    void aFullRingLosesNothingForGood() {
        for (int round = 0; counters.forwarded.get() < MAX_PAIR_ID; round++) {
            assertTrue(round < MAX_PAIR_ID, "each round must bring some");
            for (int pairId = 1; pairId <= MAX_PAIR_ID; pairId++) {
                receive(Configs.config(pairId, 1, 7, pairId));
            }
            drain();
        }
        assertTrue(counters.ringFull.get() > 0);
        assertEquals(MAX_PAIR_ID, told.size(), "each once");
        for (int pairId = 1; pairId <= MAX_PAIR_ID; pairId++) {
            assertEquals(pairId, configs.get(pairId, 1).skewTicks);
        }
    }

    @Test
    void appliesALimitedNumberAtOnce() {
        for (int revision = 1; counters.ringFull.get() == 0; revision++) {
            receive(Configs.config(1, 1, revision, 0));
        }
        assertTrue(counters.forwarded.get() > ProductConfigMap.CHANGES_PER_CALL);
        assertEquals(ProductConfigMap.CHANGES_PER_CALL, configs.applyChanges(told::add));
    }

    @Test
    void itsCountersCanBeToldFromThoseOfPricing() {
        new PricingCounters(countersManager);
        List<String> labels = new ArrayList<>();
        countersManager.forEach((id, label) -> labels.add(label));
        assertEquals(labels.size(), new HashSet<>(labels).size(), labels.toString());
    }

    @Test
    void allocatesNothingForThePricingThread() {
        ThreadMXBean threads = (ThreadMXBean) ManagementFactory.getThreadMXBean();
        int iterations = 50_000;
        ProductConfigs.ChangeListener listener = config -> { };

        changeAndApply(1, iterations, listener);
        long before = threads.getCurrentThreadAllocatedBytes();
        changeAndApply(1 + iterations, iterations, listener);
        long allocated = threads.getCurrentThreadAllocatedBytes() - before;

        assertEquals(2 * iterations, counters.forwarded.get());
        assertTrue(allocated < iterations, "allocated " + allocated + " bytes");
    }

    /** JSON, and whatever else is there for our pages, stays out of the processes that a price goes through. */
    @Test
    void onlyTheServicesOfOurPagesUseJackson() throws IOException {
        List<Path> allowed = Stream.of("control", "gateway", "json")
                .map(Path.of("src/main/java/org/starquake")::resolve).toList();
        try (Stream<Path> sources = Files.walk(Path.of("src/main/java"))) {
            for (Path source : sources.filter(Files::isRegularFile).toList()) {
                if (allowed.stream().noneMatch(source::startsWith)) {
                    String text = Files.readString(source);
                    assertFalse(text.contains("fasterxml") || text.contains("starquake.control")
                            || text.contains("starquake.gateway") || text.contains("starquake.json"), source.toString());
                }
            }
        }
    }

    private void changeAndApply(int firstRevision, int times, ProductConfigs.ChangeListener listener) {
        TierConfig config = Configs.config(1, 1, 0, 0);
        for (int i = 0; i < times; i++) {
            config.pairId = 1 + i % MAX_PAIR_ID;
            config.revision = firstRevision + i;
            receive(config);
            // Twice, because one call may only get to the end of the buffer.
            configs.applyChanges(listener);
            configs.applyChanges(listener);
            assertNotNull(configs.get(config.pairId, 1));
        }
    }

    private void receive(TierConfig config) {
        codec.encode(config, message, 0);
        agent.onFragment(message, 0, TierConfigCodec.ENCODED_LENGTH, null);
    }

    private void drain() {
        // One call may stop at the end of the buffer, so two empty ones in a row mean that nothing is left.
        while (configs.applyChanges(told::add) + configs.applyChanges(told::add) > 0) {
            Thread.onSpinWait();
        }
    }
}
