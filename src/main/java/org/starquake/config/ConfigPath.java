package org.starquake.config;

import io.aeron.Aeron;
import io.aeron.Subscription;
import org.agrona.concurrent.AgentRunner;
import org.agrona.concurrent.BackoffIdleStrategy;
import org.agrona.concurrent.UnsafeBuffer;
import org.agrona.concurrent.ringbuffer.OneToOneRingBuffer;
import org.agrona.concurrent.ringbuffer.RingBufferDescriptor;
import org.agrona.concurrent.status.CountersManager;
import org.starquake.refdata.PairRegistry;

import java.nio.ByteBuffer;

/**
 * How the desk's settings get into a process that prices: a subscription to the control service, the config thread that
 * reads it, and a ring to the pricing thread, which uses {@link #configs}. Close it after the pricing thread has
 * stopped.
 */
public final class ConfigPath implements AutoCloseable {
    public static final int STREAM_ID = 4001;
    /** Room for about 400 changes. All pairs and tiers together are 140. A power of two. */
    private static final int RING_CAPACITY = 32 * 1024;

    private final Subscription subscription;
    private final ConfigCounters counters;
    private final ProductConfigMap configs;
    private final AgentRunner runner;

    private ConfigPath(Subscription subscription, PairRegistry pairs, CountersManager countersManager) {
        this.subscription = subscription;
        counters = new ConfigCounters(countersManager);
        OneToOneRingBuffer ring = newRing(RING_CAPACITY);
        configs = new ProductConfigMap(ring, pairs.maxPairId());
        // It sleeps when idle, so it does not take a core from the pricing thread.
        runner = new AgentRunner(new BackoffIdleStrategy(), Throwable::printStackTrace, null,
                new ConfigAgent(subscription, ring, pairs.maxPairId(), counters));
    }

    static OneToOneRingBuffer newRing(int capacity) {
        return new OneToOneRingBuffer(
                new UnsafeBuffer(ByteBuffer.allocateDirect(capacity + RingBufferDescriptor.TRAILER_LENGTH)));
    }

    /**
     * Starts listening.
     *
     * @param channel the control service's, which need not be there yet
     */
    public static ConfigPath launch(Aeron aeron, String channel, PairRegistry pairs, CountersManager counters) {
        ConfigPath path = new ConfigPath(aeron.addSubscription(channel, STREAM_ID), pairs, counters);
        AgentRunner.startOnThread(path.runner);
        return path;
    }

    /**
     * For the pricing thread, and only that thread. It holds every pair, also those that another instance prices.
     */
    public ProductConfigs configs() {
        return configs;
    }

    /** Any thread may read them. */
    public ConfigCounters counters() {
        return counters;
    }

    @Override
    public void close() {
        runner.close();
        subscription.close();
    }
}
