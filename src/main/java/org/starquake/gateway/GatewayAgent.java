package org.starquake.gateway;

import io.aeron.Subscription;
import org.agrona.collections.Long2ObjectHashMap;
import org.agrona.concurrent.Agent;
import org.agrona.concurrent.ManyToOneConcurrentArrayQueue;
import org.starquake.refdata.PairRegistry;
import org.starquake.rfq.AeronRfqClient;
import org.starquake.rfq.RfqAnswer;
import org.starquake.rfq.RfqClient;
import org.starquake.rfq.RfqRequest;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Function;

/**
 * The one thread that talks to the RFQ instances and hears of the clients. The threads of HTTP give it their requests with
 * {@link #ask}, and wait.
 */
final class GatewayAgent implements Agent, RfqClient.Listener {
    /** At once. A page has one, so this is plenty, and it keeps a mistake in a page from becoming a flood. */
    static final int MAX_WAITING = 64;
    /** The client gives up after two attempts of 250 ms. So this only counts if our own thread is stuck. */
    static final long MAX_WAIT_NANOS = TimeUnit.SECONDS.toNanos(2);

    static final Outcome.Refused TOO_MANY = new Outcome.Refused(503, "Too many requests are waiting already");
    static final Outcome.Refused STOPPING = new Outcome.Refused(503, "The gateway is stopping");
    private static final Outcome.Refused STUCK = new Outcome.Refused(503, "The gateway itself took too long");
    private static final Outcome.Refused UNUSABLE =
            new Outcome.Refused(502, "The answer has something in it that cannot be shown right");

    /** A request and where its outcome goes. Handed over through the queue, so the request needs no copy. */
    private record Waiting(RfqRequest request, CompletableFuture<Outcome> outcome) {
    }

    private final AeronRfqClient client;
    private final Subscription records;
    private final ClientNames names;
    private final PairRegistry pairs;
    private final Runnable wake;
    private final long maxWaitNanos;

    private final Semaphore room;
    private final ManyToOneConcurrentArrayQueue<Waiting> arrived;
    /** By ticket. Only our own thread uses it. */
    private final Long2ObjectHashMap<Waiting> asked = new Long2ObjectHashMap<>();
    private volatile boolean stopped;
    private volatile int connectedInstances;

    /**
     * @param client     made for the listener it is given. It must have room for {@link #MAX_WAITING}
     * @param records    stream 4002
     * @param wake       called after a request was handed over, as our thread and the driver's may be asleep
     */
    GatewayAgent(Function<RfqClient.Listener, AeronRfqClient> client, Subscription records, ClientNames names,
                 PairRegistry pairs, Runnable wake, int maxWaiting, long maxWaitNanos) {
        this.client = client.apply(this);
        this.records = records;
        this.names = names;
        this.pairs = pairs;
        this.wake = wake;
        this.maxWaitNanos = maxWaitNanos;
        room = new Semaphore(maxWaiting);
        arrived = new ManyToOneConcurrentArrayQueue<>(maxWaiting);
    }

    /**
     * For the threads of HTTP. It waits, but not for long, and never behind more than so many others.
     *
     * @param request not to be used again by the caller
     */
    Outcome ask(RfqRequest request) throws InterruptedException {
        if (!room.tryAcquire()) {
            return TOO_MANY;
        }
        try {
            Waiting waiting = new Waiting(request, new CompletableFuture<>());
            if (!arrived.offer(waiting)) {
                return TOO_MANY;
            }
            if (stopped) {
                // It may have been too late for onClose to see it.
                return STOPPING;
            }
            wake.run();
            return waiting.outcome.get(maxWaitNanos, TimeUnit.NANOSECONDS);
        } catch (TimeoutException | ExecutionException e) {
            return STUCK;
        } finally {
            room.release();
        }
    }

    @Override
    public int doWork() {
        int work = client.doWork();
        for (Waiting next = arrived.poll(); next != null; next = arrived.poll()) {
            begin(next);
            work++;
        }
        int connected = client.connectedInstances();
        if (connected != connectedInstances) {
            connectedInstances = connected;
        }
        return work + names.poll(records);
    }

    /** How many can be asked now. From any thread. */
    int connectedInstances() {
        return connectedInstances;
    }

    private void begin(Waiting waiting) {
        long ticket = client.ask(waiting.request);
        if (ticket != RfqClient.NOT_SENT) {
            asked.put(ticket, waiting);
        } else {
            waiting.outcome.complete(client.connectedInstances() > 0 ? TOO_MANY : new Outcome.NoAnswer(0));
        }
    }

    @Override
    public void onAnswer(long ticket, RfqAnswer answer, long receivedNanos, long roundTripNanos, int attempts) {
        Outcome outcome;
        try {
            outcome = new Outcome.Answered(QuoteAnswer.of(answer, receivedNanos, roundTripNanos, attempts, pairs));
        } catch (IllegalArgumentException e) {
            System.err.println("An answer that cannot be shown: " + e.getMessage());
            outcome = UNUSABLE;
        }
        asked.remove(ticket).outcome.complete(outcome);
    }

    @Override
    public void onNoAnswer(long ticket, int attempts) {
        asked.remove(ticket).outcome.complete(new Outcome.NoAnswer(attempts));
    }

    /** Nobody is left waiting for an answer that will not come. */
    @Override
    public void onClose() {
        stopped = true;
        for (Waiting next = arrived.poll(); next != null; next = arrived.poll()) {
            next.outcome.complete(STOPPING);
        }
        asked.values().forEach(each -> each.outcome.complete(STOPPING));
        asked.clear();
        client.close();
        records.close();
    }

    @Override
    public String roleName() {
        return "rfq-gateway";
    }
}
