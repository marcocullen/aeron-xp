package org.starquake.control;

import io.aeron.Publication;
import io.aeron.Subscription;
import io.aeron.logbuffer.FragmentHandler;
import io.aeron.logbuffer.Header;
import org.agrona.DirectBuffer;
import org.agrona.concurrent.Agent;
import org.agrona.concurrent.EpochClock;
import org.agrona.concurrent.NanoClock;
import org.starquake.codec.DecodeResult;
import org.starquake.config.ClientListState;
import org.starquake.config.ClientListStateCodec;
import org.starquake.web.LatestSnapshot;

import java.util.concurrent.TimeUnit;

/**
 * The clients' side of the control service: sends them to the RFQ instances, reads what those have, and once a second
 * puts both together for the page. It shares a thread with the {@link ControlAgent}, so each call does little, however
 * many clients there are.
 */
final class ClientAgent implements Agent, FragmentHandler {
    private static final long EVENT_INTERVAL_NANOS = TimeUnit.SECONDS.toNanos(1);
    private static final int FRAGMENT_LIMIT = 10;

    private final ClientStore store;
    private final ClientSender sender;
    private final Subscription reports;
    private final LatestSnapshot events;
    private final NanoClock clock;
    private final EpochClock timeOfDay;

    private final RfqInstances instances = new RfqInstances();
    private final ClientListStateCodec codec = new ClientListStateCodec();
    private final ClientListState state = new ClientListState();
    private long now;
    private long nextEventNanos;
    private boolean complained;

    /**
     * @param records where the clients go
     * @param reports where the instances say what they have
     */
    ClientAgent(ClientStore store, Publication records, Subscription reports, LatestSnapshot events, NanoClock clock,
                EpochClock timeOfDay) {
        this.store = store;
        this.reports = reports;
        this.events = events;
        this.clock = clock;
        this.timeOfDay = timeOfDay;
        now = clock.nanoTime();
        sender = new ClientSender(records, store.clients(), now);
        nextEventNanos = now;
    }

    @Override
    public int doWork() {
        now = clock.nanoTime();
        int work = sender.send(store.clients(), now) + reports.poll(this, FRAGMENT_LIMIT);
        if (now - nextEventNanos >= 0) {
            nextEventNanos = now + EVENT_INTERVAL_NANOS;
            events.publish(new ClientEvent(timeOfDay.time(), sender.everythingSet().clientCount(),
                    ClientEvent.hex(sender.everythingSet().value()), sender.newestRevision(),
                    instances.states(sender, now)).json());
            work++;
        }
        return work;
    }

    @Override
    public void onFragment(DirectBuffer buffer, int offset, int length, Header header) {
        DecodeResult result = codec.decode(buffer, offset, length, state);
        if ((result != DecodeResult.OK || !instances.onState(state, sender, now)) && !complained) {
            complained = true;
            System.err.printf("Ignoring what an RFQ instance says it has. The first: %s, instance %d%n", result,
                    state.instanceId);
        }
    }

    @Override
    public String roleName() {
        return "clients";
    }
}
