package org.starquake.control;

import org.starquake.config.ClientListState;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.TimeUnit;

/** What each RFQ instance says it has, compared with what is set. */
final class RfqInstances {
    /** Each reports once a second. */
    static final long SILENT_NANOS = TimeUnit.SECONDS.toNanos(3);
    /** Whoever can reach the port could make up ids, and must not fill our memory. */
    static final int MAX_INSTANCES = 64;

    private static final class Instance {
        private final ClientListState list = new ClientListState();
        private long revision;
        private long heardAtNanos;
    }

    private final Map<Integer, Instance> instances = new TreeMap<>();

    /** @return false if we cannot use it */
    boolean onState(ClientListState state, ClientSender sender, long now) {
        Instance instance = instances.get(state.instanceId);
        if (instance == null) {
            if (state.instanceId <= ClientListState.CONTROL_SERVICE || instances.size() == MAX_INSTANCES) {
                return false;
            }
            instance = new Instance();
            instances.put(state.instanceId, instance);
        }
        boolean startedAnew = state.clientCount < instance.list.clientCount;
        long revision = sender.revisionOf(state);
        if (revision != 0 || startedAnew) {
            instance.revision = revision;
        }
        instance.list.clientCount = state.clientCount;
        instance.list.digest = state.digest;
        instance.list.ready = state.ready;
        instance.heardAtNanos = now;
        return true;
    }

    /** In the form of the event. One that is silent has an age, and nothing of it is live. */
    List<ClientEvent.Instance> states(ClientSender sender, long now) {
        List<ClientEvent.Instance> states = new ArrayList<>();
        instances.forEach((id, instance) -> {
            boolean live = now - instance.heardAtNanos <= SILENT_NANOS
                    && instance.list.clientCount == sender.everythingSet().clientCount()
                    && instance.list.digest == sender.everythingSet().value();
            states.add(new ClientEvent.Instance(id, instance.list.clientCount, ClientEvent.hex(instance.list.digest),
                    instance.revision == 0 ? null : instance.revision, instance.list.ready, live,
                    TimeUnit.NANOSECONDS.toMillis(now - instance.heardAtNanos)));
        });
        return states;
    }
}
