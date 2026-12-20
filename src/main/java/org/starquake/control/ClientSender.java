package org.starquake.control;

import io.aeron.Publication;
import io.aeron.logbuffer.BufferClaim;
import org.starquake.config.ClientListDigest;
import org.starquake.config.ClientListState;
import org.starquake.config.ClientListStateCodec;
import org.starquake.config.ClientRecord;
import org.starquake.config.ClientRecordCodec;

import java.util.BitSet;
import java.util.concurrent.TimeUnit;

/**
 * Sends the clients to the RFQ instances: a change at once, the whole list evenly over 5 seconds and then again, and
 * once a second which clients have gone out so far. Like the {@link ConfigSender} it compares what there is with what it
 * has sent, so there is no queue to fill up.
 *
 * <p>An instance is ready once it has what that last message says. So it counts only what has really gone out before it
 * on the same stream, and not a change that still waits. And it is not sent at all before the whole list has gone out
 * once, or an instance that has heard a part of the list would take it for all of it.
 */
final class ClientSender {
    static final long ROUND_NANOS = TimeUnit.SECONDS.toNanos(5);
    static final long STATE_INTERVAL_NANOS = TimeUnit.SECONDS.toNanos(1);
    /** A request may change hundreds, and then they go out at 10,000 a second, not as fast as we can. */
    private static final long CHANGE_INTERVAL_NANOS = TimeUnit.MICROSECONDS.toNanos(100);
    /** So they also bound the work of one call. */
    static final int CHANGES_AT_ONCE = 50;
    static final int REPEATS_AT_ONCE = 10;
    /** Remembers the changes of some 80 seconds at 100 a second. An instance reports every second. */
    private static final int HISTORY = 8 * 1024;

    private final Publication publication;
    private final ClientRecordCodec codec = new ClientRecordCodec();
    private final ClientListStateCodec stateCodec = new ClientListStateCodec();
    private final BufferClaim claim = new BufferClaim();

    private final BitSet changed = new BitSet();
    private final Pace changes;
    private final Pace repeats;
    private ClientRecord[] clients;
    /** Where the round is. */
    private int nextRepeat;
    private long nextStateNanos;

    /** The revision that each client last went out with. 0 for not yet. */
    private final long[] sentRevisions;
    private final ClientListDigest sent = new ClientListDigest();
    /** Of everything that is set, also what still waits. */
    private final ClientListDigest set = new ClientListDigest();
    private long newestRevision;
    private final ClientListState state = new ClientListState();

    /** The digests there were each time that everything set had gone out, and the newest revision at that moment. */
    private final long[] pastDigests = new long[HISTORY];
    private final long[] pastRevisions = new long[HISTORY];
    private int pastCount;

    /** @param clients from {@link ClientStore#clients} */
    ClientSender(Publication publication, ClientRecord[] clients, long now) {
        this.publication = publication;
        this.clients = clients;
        sentRevisions = new long[clients.length];
        for (ClientRecord client : clients) {
            set.onRecord(client.clientId, 0, client.revision);
            newestRevision = Math.max(newestRevision, client.revision);
        }
        changes = new Pace(CHANGE_INTERVAL_NANOS, CHANGES_AT_ONCE, now);
        repeats = new Pace(ROUND_NANOS / clients.length, REPEATS_AT_ONCE, now);
        nextStateNanos = now;
    }

    /** @param latest from {@link ClientStore#clients}, where a client that has changed is another object */
    int send(ClientRecord[] latest, long now) {
        if (latest != clients) {
            findChanges(latest);
        }
        int messages = 0;
        for (int next = changed.nextSetBit(0); next >= 0 && changes.isDue(now) && offer(next);
                next = changed.nextSetBit(next + 1)) {
            changes.sent();
            messages++;
        }
        while (repeats.isDue(now) && offer(nextRepeat)) {
            repeats.sent();
            nextRepeat = (nextRepeat + 1) % clients.length;
            messages++;
        }
        if (messages > 0 && hasSentEverything()) {
            remember();
        }
        if (now - nextStateNanos >= 0 && sent.clientCount() == clients.length && offerState()) {
            nextStateNanos = now + STATE_INTERVAL_NANOS;
            messages++;
        }
        return messages;
    }

    /** 5,000 comparisons, and only when something has changed. That is a few microseconds. */
    private void findChanges(ClientRecord[] latest) {
        for (int i = 0; i < latest.length; i++) {
            if (latest[i] != clients[i]) {
                changed.set(i);
                set.onRecord(latest[i].clientId, clients[i].revision, latest[i].revision);
                newestRevision = Math.max(newestRevision, latest[i].revision);
            }
        }
        clients = latest;
    }

    private boolean offer(int index) {
        ClientRecord client = clients[index];
        if (publication.tryClaim(ClientRecordCodec.encodedLength(client), claim) <= 0) {
            return false;
        }
        codec.encode(client, claim.buffer(), claim.offset());
        claim.commit();
        sent.onRecord(client.clientId, sentRevisions[index], client.revision);
        sentRevisions[index] = client.revision;
        changed.clear(index);
        return true;
    }

    private boolean offerState() {
        if (publication.tryClaim(ClientListStateCodec.ENCODED_LENGTH, claim) <= 0) {
            return false;
        }
        state.instanceId = ClientListState.CONTROL_SERVICE;
        state.clientCount = sent.clientCount();
        state.digest = sent.value();
        state.ready = true;
        stateCodec.encode(state, claim.buffer(), claim.offset());
        claim.commit();
        return true;
    }

    private boolean hasSentEverything() {
        return sent.clientCount() == clients.length && sent.value() == set.value();
    }

    private void remember() {
        int last = (pastCount - 1) & HISTORY - 1;
        if (pastCount == 0 || pastDigests[last] != sent.value()) {
            pastDigests[pastCount & HISTORY - 1] = sent.value();
            pastRevisions[pastCount & HISTORY - 1] = newestRevision;
            pastCount++;
        }
    }

    /**
     * What somebody with this list has for certain: every change up to this revision.
     *
     * @return 0 if we cannot tell. It may lack a message, or be in the middle of several changes
     */
    long revisionOf(ClientListState list) {
        if (list.clientCount != clients.length) {
            return 0;
        }
        for (int i = pastCount - 1; i >= Math.max(0, pastCount - HISTORY); i--) {
            if (pastDigests[i & HISTORY - 1] == list.digest) {
                return pastRevisions[i & HISTORY - 1];
            }
        }
        return 0;
    }

    /** How many clients there are, and the digest of everything that is set for them. */
    ClientListDigest everythingSet() {
        return set;
    }

    long newestRevision() {
        return newestRevision;
    }
}
