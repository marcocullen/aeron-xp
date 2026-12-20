package org.starquake.rfq;

import io.aeron.Subscription;
import io.aeron.logbuffer.FragmentHandler;
import io.aeron.logbuffer.Header;
import org.agrona.DirectBuffer;
import org.agrona.collections.Long2LongHashMap;
import org.agrona.concurrent.Agent;
import org.agrona.concurrent.ringbuffer.OneToOneRingBuffer;
import org.starquake.codec.DecodeResult;
import org.starquake.config.ClientListState;
import org.starquake.config.ClientListStateCodec;
import org.starquake.config.ClientRecord;
import org.starquake.config.ClientRecordCodec;
import org.starquake.config.OverlayProblem;

/**
 * Runs on a thread of its own. It reads what the control service says about clients, and puts in the ring only what the
 * service thread must act on: clients that are good and newer than before, and how many there are. The messages go in as
 * they came, and in the order they came.
 */
final class ClientRecordAgent implements Agent, FragmentHandler {
    private static final int FRAGMENT_LIMIT = 50;

    private final Subscription subscription;
    private final OneToOneRingBuffer ring;
    private final ClientCounters counters;

    private final ClientRecordCodec recordCodec = new ClientRecordCodec();
    private final ClientRecord record = new ClientRecord();
    private final ClientListStateCodec listCodec = new ClientListStateCodec();
    private final ClientListState list = new ClientListState();
    /** The revision last put in the ring, by client. 0 for none, so only a positive one is ever newer. */
    private final Long2LongHashMap forwarded = new Long2LongHashMap(0);

    ClientRecordAgent(Subscription subscription, OneToOneRingBuffer ring, ClientCounters counters) {
        this.subscription = subscription;
        this.ring = ring;
        this.counters = counters;
    }

    @Override
    public int doWork() {
        return subscription.poll(this, FRAGMENT_LIMIT);
    }

    @Override
    public void onFragment(DirectBuffer buffer, int offset, int length, Header header) {
        counters.received.incrementOrdered();
        DecodeResult result = recordCodec.decode(buffer, offset, length, record);
        if (result == DecodeResult.OK) {
            onRecord(buffer, offset, length);
        } else if (result == DecodeResult.WRONG_TEMPLATE
                && listCodec.decode(buffer, offset, length, list) == DecodeResult.OK) {
            onList(buffer, offset, length);
        } else {
            counters.malformed.incrementOrdered();
        }
    }

    private void onRecord(DirectBuffer buffer, int offset, int length) {
        if (record.check() != OverlayProblem.NONE) {
            counters.refused.incrementOrdered();
        } else if (record.revision <= forwarded.get(record.clientId)) {
            counters.notNewer.incrementOrdered();
        } else if (!forward(ClientBook.RECORD, buffer, offset, length)) {
            // Not remembered as forwarded, so the next repeat is still news.
            counters.ringFull.incrementOrdered();
        } else {
            forwarded.put(record.clientId, record.revision);
            counters.forwarded.incrementOrdered();
        }
    }

    private void onList(DirectBuffer buffer, int offset, int length) {
        if (list.instanceId != ClientListState.CONTROL_SERVICE) {
            counters.refused.incrementOrdered();
        } else if (!forward(ClientBook.LIST, buffer, offset, length)) {
            counters.ringFull.incrementOrdered();
        } else {
            counters.lists.incrementOrdered();
        }
    }

    private boolean forward(int type, DirectBuffer buffer, int offset, int length) {
        int index = ring.tryClaim(type, length);
        if (index < 0) {
            return false;
        }
        ring.buffer().putBytes(index, buffer, offset, length);
        ring.commit(index);
        return true;
    }

    @Override
    public String roleName() {
        return "rfq-clients";
    }
}
