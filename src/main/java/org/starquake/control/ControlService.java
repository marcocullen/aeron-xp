package org.starquake.control;

import io.aeron.Aeron;
import io.aeron.Publication;
import io.aeron.Subscription;
import org.agrona.CloseHelper;
import org.agrona.concurrent.AgentRunner;
import org.agrona.concurrent.BackoffIdleStrategy;
import org.agrona.concurrent.CompositeAgent;
import org.agrona.concurrent.SystemEpochClock;
import org.agrona.concurrent.SystemNanoClock;
import org.starquake.config.ClientStreams;
import org.starquake.config.ConfigPath;
import org.starquake.refdata.ClientTier;
import org.starquake.refdata.PairRegistry;
import org.starquake.runtime.Channels;
import org.starquake.web.LatestSnapshot;
import org.starquake.web.SnapshotServer;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.file.Path;
import java.util.Map;

/**
 * The control service: the settings of the tiers and the clients, a thread that talks to the pricing and RFQ instances,
 * and a web server for both pages of the desk.
 */
final class ControlService implements AutoCloseable {
    private final Publication config;
    private final Publication clientRecords;
    private final Subscription instances;
    private final Subscription[] subscriptions = new Subscription[ClientTier.COUNT];
    private final SnapshotServer http;
    private final AgentRunner runner;

    /** @param instancesChannel where the RFQ instances say what they have */
    ControlService(Aeron aeron, String configChannel, String houseChannel, String clientChannel,
                   String instancesChannel, ConfigStore store, ClientStore clients, PairRegistry pairs,
                   InetSocketAddress address, Path staticDir) throws IOException {
        LatestSnapshot snapshots = new LatestSnapshot();
        LatestSnapshot clientEvents = new LatestSnapshot();
        config = aeron.addPublication(configChannel, ConfigPath.STREAM_ID);
        clientRecords = aeron.addPublication(configChannel, ClientStreams.RECORDS_STREAM_ID);
        instances = aeron.addSubscription(instancesChannel, ClientStreams.INSTANCES_STREAM_ID);
        String tiersChannel = Channels.onOneSocket(aeron, clientChannel);
        for (ClientTier tier : ClientTier.values()) {
            subscriptions[tier.id] = aeron.addSubscription(
                    tier == ClientTier.HOUSE ? houseChannel : tiersChannel, tier.streamId);
        }
        ClientsHandler clientsHandler = new ClientsHandler(clients, pairs);
        // After the rest: if the port is taken this throws, and closing Aeron cleans up.
        http = new SnapshotServer(address, staticDir, snapshots, "/control/", SnapshotServer.Access.OWN_PAGES,
                Map.of("/changes", new ChangesHandler(store, pairs),
                        "/clients", clientsHandler::find,
                        "/clients/changes", clientsHandler::change,
                        "/clients/events", SnapshotServer.events(clientEvents)));
        // It sleeps when idle: nothing here is on a price's path.
        runner = new AgentRunner(new BackoffIdleStrategy(), Throwable::printStackTrace, null, new CompositeAgent(
                new ControlAgent(store, config, subscriptions, pairs, snapshots, SystemNanoClock.INSTANCE,
                        SystemEpochClock.INSTANCE),
                new ClientAgent(clients, clientRecords, instances, clientEvents, SystemNanoClock.INSTANCE,
                        SystemEpochClock.INSTANCE)));
        AgentRunner.startOnThread(runner);
    }

    int httpPort() {
        return http.port();
    }

    @Override
    public void close() {
        CloseHelper.closeAll(runner, http, config, clientRecords, instances);
        CloseHelper.closeAll(subscriptions);
    }
}
