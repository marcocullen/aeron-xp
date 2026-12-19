package org.starquake.control;

import io.aeron.Aeron;
import io.aeron.Publication;
import io.aeron.Subscription;
import org.agrona.CloseHelper;
import org.agrona.concurrent.AgentRunner;
import org.agrona.concurrent.BackoffIdleStrategy;
import org.agrona.concurrent.SystemEpochClock;
import org.agrona.concurrent.SystemNanoClock;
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

/** The control service: the settings, a thread that talks to the pricing instances, and a web server for the panel. */
final class ControlService implements AutoCloseable {
    private final Publication config;
    private final Subscription[] subscriptions = new Subscription[ClientTier.COUNT];
    private final SnapshotServer http;
    private final AgentRunner runner;

    ControlService(Aeron aeron, String configChannel, String houseChannel, String clientChannel, ConfigStore store,
                   PairRegistry pairs, InetSocketAddress address, Path staticDir) throws IOException {
        LatestSnapshot snapshots = new LatestSnapshot();
        config = aeron.addPublication(configChannel, ConfigPath.STREAM_ID);
        String tiersChannel = Channels.onOneSocket(aeron, clientChannel);
        for (ClientTier tier : ClientTier.values()) {
            subscriptions[tier.id] = aeron.addSubscription(
                    tier == ClientTier.HOUSE ? houseChannel : tiersChannel, tier.streamId);
        }
        // After the rest: if the port is taken this throws, and closing Aeron cleans up.
        http = new SnapshotServer(address, staticDir, snapshots, "/control/", SnapshotServer.Access.OWN_PAGES,
                Map.of("/changes", new ChangesHandler(store, pairs)));
        // It sleeps when idle: nothing here is on a price's path.
        runner = new AgentRunner(new BackoffIdleStrategy(), Throwable::printStackTrace, null,
                new ControlAgent(store, config, subscriptions, pairs, snapshots, SystemNanoClock.INSTANCE,
                        SystemEpochClock.INSTANCE));
        AgentRunner.startOnThread(runner);
    }

    int httpPort() {
        return http.port();
    }

    @Override
    public void close() {
        CloseHelper.closeAll(runner, http, config);
        CloseHelper.closeAll(subscriptions);
    }
}
