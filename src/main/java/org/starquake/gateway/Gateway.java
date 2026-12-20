package org.starquake.gateway;

import io.aeron.Aeron;
import io.aeron.Subscription;
import org.agrona.CloseHelper;
import org.agrona.concurrent.AgentRunner;
import org.agrona.concurrent.SystemNanoClock;
import org.agrona.concurrent.status.CountersManager;
import org.starquake.config.ClientStreams;
import org.starquake.refdata.PairRegistry;
import org.starquake.rfq.AeronRfqClient;
import org.starquake.rfq.RfqClientCounters;
import org.starquake.web.SnapshotServer;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ThreadLocalRandom;

/** What stands between the page and the RFQ instances: a web server, and a thread that asks for it. */
final class Gateway implements AutoCloseable {
    private final SnapshotServer http;
    private final AgentRunner runner;
    private final GatewayAgent agent;

    /**
     * @param aeron         of a driver from {@link org.starquake.rfq.RfqChannels#driverContext}. The caller closes it
     * @param configChannel where the control service says who the clients are
     * @param wakeDriver    called when there is something to send, in case the driver's thread is asleep
     */
    Gateway(Aeron aeron, List<AeronRfqClient.Instance> instances, String configChannel, PairRegistry pairs,
            CountersManager counters, Runnable wakeDriver, InetSocketAddress address, Path staticDir) throws IOException {
        QuietIdleStrategy idle = new QuietIdleStrategy();
        ClientNames names = new ClientNames(pairs);
        Subscription records = aeron.addSubscription(configChannel, ClientStreams.RECORDS_STREAM_ID);
        agent = new GatewayAgent(listener -> new AeronRfqClient(aeron, instances, SystemNanoClock.INSTANCE,
                ThreadLocalRandom.current(), AeronRfqClient.DEFAULT_TIMEOUT_NANOS, GatewayAgent.MAX_WAITING,
                new RfqClientCounters(counters), listener), records, names, pairs, () -> {
                    idle.wake();
                    wakeDriver.run();
                }, GatewayAgent.MAX_WAITING, GatewayAgent.MAX_WAIT_NANOS);
        GatewayHandlers handlers = new GatewayHandlers(agent, names, pairs);
        // After the rest: if the port is taken this throws, and closing Aeron cleans up.
        http = new SnapshotServer(address, staticDir, null, "/rfq/", SnapshotServer.Access.OWN_PAGES,
                Map.of("/clients", handlers::clients, "/quotes", handlers::quotes));
        runner = new AgentRunner(idle, Throwable::printStackTrace, null, agent);
        AgentRunner.startOnThread(runner);
    }

    int httpPort() {
        return http.port();
    }

    int connectedInstances() {
        return agent.connectedInstances();
    }

    /** Our thread first: it tells everyone who waits that nothing will come. */
    @Override
    public void close() {
        CloseHelper.closeAll(runner, http);
    }
}
