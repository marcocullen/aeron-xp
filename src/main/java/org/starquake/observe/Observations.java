package org.starquake.observe;

import io.aeron.Aeron;
import io.aeron.Publication;
import org.agrona.concurrent.AgentRunner;
import org.agrona.concurrent.BackoffIdleStrategy;
import org.agrona.concurrent.SystemNanoClock;
import org.agrona.concurrent.status.CountersReader;

/**
 * Observation of one process: the ring its critical thread writes to, the thread that drains it, and the publication to
 * the observation service. Close it after the critical thread has stopped.
 */
public final class Observations implements AutoCloseable {
    public static final int STREAM_ID = 3001;
    /**
     * Room for half a second of records, so that the observer thread may pause that long. A power of two.
     *
     * <p>At 200,000 ticks a second the engine writes the most: a record of 32 bytes for each quote, one of 32 for each
     * book, nearly as many, and one of 56 for each price, some 20,000. That is 14 MB a second, so 7 MB for half of one.
     */
    static final int RING_CAPACITY = 8 * 1024 * 1024;

    private final ObserverAgent observer;
    private final Publication publication;
    private final AgentRunner runner;

    private Observations(ObserverAgent observer, Publication publication) {
        this.observer = observer;
        this.publication = publication;
        // It sleeps when idle, so it does not take a core from the critical thread.
        this.runner = new AgentRunner(new BackoffIdleStrategy(), Throwable::printStackTrace, null, observer);
    }

    /**
     * @param processName unique among all processes the service hears from
     * @param channel     the address of the observation service, which need not be there
     * @param counters    the process's own counters, all reported by label
     */
    public static Observations launch(Aeron aeron, String processName, ProcessKind kind, String channel,
                                      CountersReader counters) {
        Publication publication = aeron.addPublication(channel, STREAM_ID);
        Observations observations = new Observations(new ObserverAgent(processName, kind, RING_CAPACITY, counters,
                publication, SystemNanoClock.INSTANCE), publication);
        AgentRunner.startOnThread(observations.runner);
        return observations;
    }

    /** For the critical thread of a feed handler, and only that thread. */
    public FeedObserver feed() {
        return observer.ring();
    }

    /** For the critical thread of an engine, and only that thread. */
    public EngineObserver engine() {
        return observer.ring();
    }

    /** For the service thread of an RFQ instance, and only that thread. */
    public RfqObserver rfq() {
        return observer.ring();
    }

    /** The last second's total latency in one line, for a console. Empty until the first second is over. */
    public String summary() {
        return observer.summary();
    }

    @Override
    public void close() {
        runner.close();
        publication.close();
    }
}
