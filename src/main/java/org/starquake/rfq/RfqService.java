package org.starquake.rfq;

import io.aeron.Aeron;
import io.aeron.ExclusivePublication;
import io.aeron.Subscription;
import org.agrona.concurrent.Agent;
import org.agrona.concurrent.AgentRunner;
import org.agrona.concurrent.BackoffIdleStrategy;
import org.agrona.concurrent.NanoClock;
import org.agrona.concurrent.UnsafeBuffer;
import org.agrona.concurrent.ringbuffer.OneToOneRingBuffer;
import org.agrona.concurrent.ringbuffer.RingBufferDescriptor;
import org.agrona.concurrent.status.CountersManager;
import org.starquake.config.ClientStreams;
import org.starquake.observe.RfqObserver;
import org.starquake.refdata.ClientTier;
import org.starquake.refdata.PairRegistry;
import org.starquake.runtime.Channels;
import org.starquake.runtime.WatchedIdle;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;

/**
 * One RFQ instance: its streams, its two threads and the ring between them. Nothing it listens to need be there yet. It
 * answers {@code NOT_READY} until it has heard of every client.
 */
public final class RfqService implements AutoCloseable {
    /** Room for the whole list of 5,000 clients at once, if few have settings for single pairs. A power of two. */
    static final int RING_CAPACITY = 1024 * 1024;

    private final List<AutoCloseable> streams = new ArrayList<>();
    private final RfqCounters counters;
    private final ClientCounters clientCounters;
    private final RfqServiceAgent serviceAgent;
    private final ClientRecordAgent recordAgent;
    private final AgentRunner serviceRunner;
    private final AgentRunner recordRunner;

    public RfqService(Aeron aeron, RfqServiceArgs args, PairRegistry pairs, NanoClock clock, RfqObserver observer,
                      CountersManager countersManager) {
        this(aeron, args, pairs, clock, observer, countersManager, RING_CAPACITY);
    }

    RfqService(Aeron aeron, RfqServiceArgs args, PairRegistry pairs, NanoClock clock, RfqObserver observer,
               CountersManager countersManager, int ringCapacity) {
        counters = new RfqCounters(countersManager);
        clientCounters = new ClientCounters(countersManager);
        OneToOneRingBuffer ring = new OneToOneRingBuffer(new UnsafeBuffer(
                ByteBuffer.allocateDirect(ringCapacity + RingBufferDescriptor.TRAILER_LENGTH)));
        ClientBook clients = new ClientBook(ring);
        QuoteMatcher board = new QuoteMatcher(pairs);
        QuoteReader quotes = new QuoteReader(board, pairs, args.clocksCompare(), clock, observer, counters);
        RequestServer requests = new RequestServer(aeron, args, pairs, board, clients, clock, observer, counters);

        String clientChannel = Channels.onOneSocket(aeron, args.clientChannel());
        for (ClientTier tier : ClientTier.values()) {
            if (tier != ClientTier.HOUSE) {
                streams.add(aeron.addSubscription(clientChannel, tier.streamId,
                        image -> quotes.onImage(tier.id, image), image -> { }));
            }
        }
        Subscription records = aeron.addSubscription(args.configChannel(), ClientStreams.RECORDS_STREAM_ID);
        streams.add(records);
        ExclusivePublication toControl = aeron.addExclusivePublication(args.instancesChannel(),
                ClientStreams.INSTANCES_STREAM_ID);
        streams.add(toControl);
        streams.add(aeron.addSubscription(args.requestChannel(), RfqChannels.REQUEST_STREAM_ID, requests::onImage,
                image -> { }));

        serviceAgent = new RfqServiceAgent(args.instanceId(), quotes, clients, requests, toControl, clock,
                counters);
        recordAgent = new ClientRecordAgent(records, ring, clientCounters);
        serviceRunner = new AgentRunner(new WatchedIdle(RfqChannels.idleStrategy(), counters.serviceWorkingNanos),
                Throwable::printStackTrace, null, serviceAgent);
        recordRunner = new AgentRunner(new BackoffIdleStrategy(), Throwable::printStackTrace, null, recordAgent);
    }

    /** Starts both threads. */
    public void start() {
        AgentRunner.startOnThread(recordRunner);
        AgentRunner.startOnThread(serviceRunner);
    }

    /** For tests that take the threads' steps themselves instead of starting them. */
    Agent serviceAgent() {
        return serviceAgent;
    }

    Agent recordAgent() {
        return recordAgent;
    }

    /** Any thread may read them. */
    public RfqCounters counters() {
        return counters;
    }

    /** Any thread may read them. */
    public ClientCounters clientCounters() {
        return clientCounters;
    }

    /** The sessions' answer streams are closed with the Aeron client. */
    @Override
    public void close() throws Exception {
        serviceRunner.close();
        recordRunner.close();
        for (AutoCloseable stream : streams) {
            stream.close();
        }
    }
}
