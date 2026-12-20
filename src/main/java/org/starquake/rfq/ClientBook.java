package org.starquake.rfq;

import org.agrona.MutableDirectBuffer;
import org.agrona.collections.Int2ObjectHashMap;
import org.agrona.concurrent.MessageHandler;
import org.agrona.concurrent.ringbuffer.OneToOneRingBuffer;
import org.starquake.codec.DecodeResult;
import org.starquake.config.ClientListDigest;
import org.starquake.config.ClientListState;
import org.starquake.config.ClientListStateCodec;
import org.starquake.config.ClientRecord;
import org.starquake.config.ClientRecordCodec;

/**
 * Every client this instance has heard of. It belongs to the service thread, and shares nothing but the ring with the
 * thread that reads the records, which has checked all that is in it. So a client changes between two requests, never
 * during one.
 *
 * <p>Memory is taken for a client that is new, never for a change.
 */
final class ClientBook {
    // Types of message in the ring, each as it came from the control service.
    static final int RECORD = 1;
    static final int LIST = 2;

    /** A change costs a decode and a copy, so many are spread over turns. The whole list of 5,000 takes some 160. */
    static final int CHANGES_PER_CALL = 32;

    private final OneToOneRingBuffer ring;
    private final Int2ObjectHashMap<KnownClient> clients = new Int2ObjectHashMap<>();
    private final ClientListDigest digest = new ClientListDigest();
    private final ClientRecordCodec recordCodec = new ClientRecordCodec();
    private final ClientRecord received = new ClientRecord();
    private final ClientListStateCodec listCodec = new ClientListStateCodec();
    private final ClientListState controlHas = new ClientListState();
    // Kept in a field, because a new lambda for each call would allocate.
    private final MessageHandler onMessage = this::onMessage;
    private long now;
    private boolean ready;

    ClientBook(OneToOneRingBuffer ring) {
        this.ring = ring;
    }

    /** Takes in at most {@link #CHANGES_PER_CALL} of what is waiting. @return how many */
    int applyChanges(long now) {
        this.now = now;
        return ring.read(onMessage, CHANGES_PER_CALL);
    }

    private void onMessage(int type, MutableDirectBuffer buffer, int index, int length) {
        if (type == RECORD && recordCodec.decode(buffer, index, length, received) == DecodeResult.OK) {
            onRecord();
        } else if (type == LIST && listCodec.decode(buffer, index, length, controlHas) == DecodeResult.OK) {
            // It left the control service behind all the records that it counts, and came here behind them too. So if we
            // have the same now, we have had everything. From then on a missed change is only late.
            ready |= controlHas.clientCount == digest.clientCount() && controlHas.digest == digest.value();
        }
    }

    private void onRecord() {
        KnownClient client = clients.get(received.clientId);
        if (client == null) {
            client = new KnownClient();
            client.record.copyFrom(received);
            client.fill(now);
            clients.put(received.clientId, client);
            digest.onRecord(received.clientId, 0, received.revision);
        } else {
            digest.onRecord(received.clientId, client.record.revision, received.revision);
            client.record.copyFrom(received);
        }
    }

    /** @return null if it has not been heard of */
    KnownClient get(int clientId) {
        return clients.get(clientId);
    }

    /** Whether the whole list has been heard once. It stays so, also if the control service stops. */
    boolean isReady() {
        return ready;
    }

    void describe(ClientListState into) {
        into.clientCount = digest.clientCount();
        into.digest = digest.value();
        into.ready = ready;
    }
}
