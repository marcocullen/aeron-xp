package org.starquake.observe;

import io.aeron.Aeron;
import io.aeron.Subscription;
import org.agrona.CloseHelper;
import org.agrona.concurrent.AgentRunner;
import org.agrona.concurrent.BackoffIdleStrategy;
import org.agrona.concurrent.SystemEpochClock;
import org.agrona.concurrent.SystemNanoClock;
import org.starquake.web.LatestSnapshot;
import org.starquake.web.SnapshotServer;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.file.Path;
import java.util.Map;

/** The observation service: one thread that listens to the processes, and a web server for what it has heard. */
final class ObservationService implements AutoCloseable {
    private final SnapshotServer http;
    private final Subscription subscription;
    private final AgentRunner runner;

    ObservationService(Aeron aeron, String channel, int httpPort, Path staticDir) throws IOException {
        LatestSnapshot snapshots = new LatestSnapshot();
        subscription = aeron.addSubscription(channel, Observations.STREAM_ID);
        // After the subscription: if the port is taken this throws, and closing Aeron cleans up the rest.
        http = new SnapshotServer(new InetSocketAddress(httpPort), staticDir, snapshots, "/",
                SnapshotServer.Access.ANY_PAGE, Map.of());
        runner = new AgentRunner(new BackoffIdleStrategy(), Throwable::printStackTrace, null,
                new ObservationServiceAgent(subscription, snapshots, SystemNanoClock.INSTANCE,
                        SystemEpochClock.INSTANCE));
        AgentRunner.startOnThread(runner);
    }

    int httpPort() {
        return http.port();
    }

    @Override
    public void close() {
        CloseHelper.closeAll(runner, subscription, http);
    }
}
