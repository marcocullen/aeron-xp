package org.starquake.rfq;

import org.agrona.concurrent.SystemNanoClock;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.starquake.config.ClientRecord;
import org.starquake.config.Overlay;

import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.starquake.rfq.Boards.EURUSD;
import static org.starquake.rfq.Boards.GOLD;

/** The service with both its threads running, as it does in its own process. */
@Timeout(30)
class RfqServiceThreadsTest {
    private static final long BID = 110_000_000;
    private static final long ASK = 110_010_000;
    private static final long TICK = 1_000;

    /** Every field differs between the two versions, so an answer made from a mixture would match neither. */
    @Test
    void aClientsChangeNeverShowsHalf() throws Exception {
        try (RfqRig rig = new RfqRig(SystemNanoClock.INSTANCE); RfqRig.Engine engine = rig.new Engine()) {
            rig.service.start();
            RfqRig.Control control = rig.new Control();
            control.send(version(1));
            control.sendList();
            RfqRig.Session session = rig.newSession();
            while (!session.isOpen() || rig.service.clientCounters().lists.get() == 0) {
                RfqRig.spin();
            }
            int[] seen = new int[2];
            long revision = 1;
            int sent = 0;
            while (seen[0] < 2_000 || seen[1] < 2_000) {
                RfqRig.spin();
                if (sent % 1_000 == 0) {
                    engine.send(Boards.quote(GOLD, EURUSD, 1_000_000, BID, ASK));
                    engine.send(Boards.quote(GOLD, Boards.pairId("GBPUSD"), 1_000_000, BID, ASK));
                }
                control.send(version(++revision));
                session.send(request(EURUSD, sent++));
                session.send(request(Boards.pairId("GBPUSD"), sent++));
                session.read();
                for (RfqAnswer answer : session.received) {
                    check(answer, seen);
                }
                session.received.clear();
            }
            assertEquals(0, rig.counters.answersDropped.get());
        }
    }

    /** Even revisions have a wide price and a small limit, odd ones the other way round. GBPUSD has its own. */
    private static ClientRecord version(long revision) {
        ClientRecord client = Boards.client(GOLD);
        client.revision = revision;
        client.maxRequestsPerSecond = ClientRecord.MAX_REQUESTS_PER_SECOND;
        boolean even = revision % 2 == 0;
        Boards.set(client.general, even ? 20 : 1, even ? 10 : -5, 1, even ? 1_000_000 : 500_000);
        Overlay own = client.own(Boards.pairId("GBPUSD"));
        Boards.set(own, even ? 3 : 40, even ? -7 : 9, 1, even ? 500_000 : 1_000_000);
        return client;
    }

    private static RfqRequest request(int pairId, long id) {
        RfqRequest request = Boards.request(pairId, 400_000 + id % 2 * 200_000);
        request.requestId = id;
        // Half the requests are below both limits, and the others between the two.
        request.amount = id / 2 % 2 == 0 ? 400_000 : 600_000;
        request.maxResults = 1;
        return request;
    }

    private static void check(RfqAnswer answer, int[] seen) {
        if (answer.status == RfqStatus.BUSY.id || answer.status == RfqStatus.NO_PRICE.id) {
            return;
        }
        boolean even = answer.clientRevision % 2 == 0;
        boolean isEurusd = answer.requestId % 2 == 0;
        boolean large = answer.requestId / 2 % 2 != 0;
        boolean overLimit = large && even != isEurusd;
        assertEquals(overLimit ? RfqStatus.NO_MATCH.id : RfqStatus.QUOTED.id, answer.status);
        if (!overLimit) {
            int markup = isEurusd ? even ? 20 : 1 : even ? 3 : 40;
            int skew = isEurusd ? even ? 10 : -5 : even ? -7 : 9;
            assertEquals(BID + (skew - markup) * TICK, answer.bids[0]);
            assertEquals(ASK + (skew + markup) * TICK, answer.asks[0]);
        }
        seen[even ? 1 : 0]++;
    }

    /** The control service spreads them over 5 seconds. All at once is harder. */
    @Test
    void hearsFiveThousandClientsWithoutLosingOne() throws Exception {
        try (RfqRig rig = new RfqRig(SystemNanoClock.INSTANCE)) {
            rig.service.start();
            RfqRig.Control control = rig.new Control();
            ClientRecord client = Boards.client(GOLD);
            long started = System.nanoTime();
            for (int id = 1; id <= 5_000; id++) {
                client.clientId = id;
                client.name("Client number " + id);
                control.send(client);
            }
            control.sendList();
            RfqRig.Session session = rig.newSession();
            RfqRequest request = Boards.request(EURUSD, 1_000_000);
            request.clientId = 5_000;
            int status;
            do {
                session.received.clear();
                session.send(request);
                while (session.received.isEmpty()) {
                    session.read();
                    RfqRig.spin();
                }
                status = session.received.getFirst().status;
            } while (status == RfqStatus.NOT_READY.id);
            assertTrue(System.nanoTime() - started < TimeUnit.SECONDS.toNanos(5));
            assertEquals(RfqStatus.NO_PRICE.id, status);
            assertEquals(5_000, rig.service.clientCounters().forwarded.get());
            assertEquals(0, rig.service.clientCounters().ringFull.get());
        }
    }

    @Test
    void itsArgumentsMustMakeSense() {
        RfqServiceArgs args = RfqServiceArgs.parse("2", "a", "b", "c", "d", "e", "f", "false");
        assertEquals(new RfqServiceArgs(2, "a", "b", "c", "d", "e", "f", false), args);
        assertThrows(IllegalArgumentException.class, () -> RfqServiceArgs.parse("2", "a"));
        assertThrows(IllegalArgumentException.class, () -> RfqServiceArgs.parse("0", "a", "b", "c", "d", "e", "f", "true"));
        assertThrows(IllegalArgumentException.class, () -> RfqServiceArgs.parse("1", "a", "b", "c", "d", "e", "f", "yes"));
    }
}
