package org.starquake.rfq;

import io.aeron.ExclusivePublication;
import io.aeron.logbuffer.BufferClaim;
import org.agrona.concurrent.Agent;
import org.agrona.concurrent.NanoClock;
import org.starquake.config.ClientListState;
import org.starquake.config.ClientListStateCodec;

import java.util.concurrent.TimeUnit;

/**
 * A whole RFQ instance on one thread, but for reading the clients' records. Each turn it takes in the quotes that have
 * arrived, then changed clients, then answers requests. Each of these is bounded, so however much there is of one, the
 * others get their turn.
 *
 * <p>Once a second it also says which clients it has. This thread does that itself: it owns the map and the digest, so
 * there is nothing to share, and what it says is what it answers with. It costs a little less than one more answer.
 */
final class RfqServiceAgent implements Agent {
    private static final long LIST_INTERVAL_NANOS = TimeUnit.SECONDS.toNanos(1);

    private final QuoteReader quotes;
    private final ClientBook clients;
    private final RequestServer requests;
    private final ExclusivePublication toControl;
    private final NanoClock clock;
    private final RfqCounters counters;

    private final ClientListState list = new ClientListState();
    private final ClientListStateCodec codec = new ClientListStateCodec();
    private final BufferClaim claim = new BufferClaim();
    private long nextListNanos;
    private boolean saidReady;

    RfqServiceAgent(int instanceId, QuoteReader quotes, ClientBook clients, RequestServer requests,
                    ExclusivePublication toControl, NanoClock clock, RfqCounters counters) {
        this.quotes = quotes;
        this.clients = clients;
        this.requests = requests;
        this.toControl = toControl;
        this.clock = clock;
        this.counters = counters;
        list.instanceId = instanceId;
        nextListNanos = clock.nanoTime();
    }

    @Override
    public int doWork() {
        int work = quotes.poll();
        long now = clock.nanoTime();
        work += clients.applyChanges(now);
        if (!saidReady && clients.isReady()) {
            saidReady = true;
            counters.ready.incrementOrdered();
        }
        if (now - nextListNanos >= 0) {
            nextListNanos = now + LIST_INTERVAL_NANOS;
            sayWhatWeHave();
        }
        return work + requests.serve();
    }

    private void sayWhatWeHave() {
        // If the control service is not there it is not sent. The next one says the same or better.
        if (toControl.tryClaim(ClientListStateCodec.ENCODED_LENGTH, claim) > 0) {
            clients.describe(list);
            codec.encode(list, claim.buffer(), claim.offset());
            claim.commit();
        }
    }

    @Override
    public String roleName() {
        return "rfq-service";
    }
}
