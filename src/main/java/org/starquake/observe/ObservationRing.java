package org.starquake.observe;

import org.agrona.BitUtil;
import org.agrona.BufferUtil;
import org.agrona.DirectBuffer;
import org.agrona.concurrent.AtomicBuffer;
import org.agrona.concurrent.MessageHandler;
import org.agrona.concurrent.UnsafeBuffer;
import org.agrona.concurrent.ringbuffer.OneToOneRingBuffer;
import org.agrona.concurrent.ringbuffer.RingBufferDescriptor;

import java.util.concurrent.atomic.AtomicLong;

/**
 * Carries times from the critical thread to the observer thread. Each call on the critical thread writes one record of
 * plain times. The subtracting is left to the reader.
 *
 * <p>If the ring is full the record is dropped and counted: the critical thread never waits. One writer, one reader.
 */
final class ObservationRing implements FeedObserver, EngineObserver {
    /** Receives the stages, on the observer thread. */
    @FunctionalInterface
    interface StageRecorder {
        void record(Stage stage, long nanos);
    }

    private static final int QUOTE_SENT = 1;
    private static final int QUOTE_STORED = 2;
    private static final int PRICE_SENT = 3;

    private static final int QUOTE_SENT_LENGTH = 5 * BitUtil.SIZE_OF_LONG;
    private static final int QUOTE_STORED_LENGTH = 3 * BitUtil.SIZE_OF_LONG;
    private static final int PRICE_SENT_LENGTH = 7 * BitUtil.SIZE_OF_LONG;

    private final OneToOneRingBuffer ring;
    private final AtomicBuffer buffer;
    /** Only the critical thread writes it. */
    private final AtomicLong lost = new AtomicLong();

    private final MessageHandler reader;

    /** @param capacity in bytes, a power of two */
    ObservationRing(int capacity, StageRecorder recorder) {
        ring = new OneToOneRingBuffer(new UnsafeBuffer(BufferUtil.allocateDirectAligned(
                capacity + RingBufferDescriptor.TRAILER_LENGTH, BitUtil.CACHE_LINE_LENGTH)));
        buffer = ring.buffer();
        reader = (type, source, index, length) -> read(type, source, index, recorder);
    }

    @Override
    public void onQuoteSent(long vendorSent, long received, long mapped, long cleansed, long sent) {
        int index = ring.tryClaim(QUOTE_SENT, QUOTE_SENT_LENGTH);
        if (index < 0) {
            countLost();
            return;
        }
        buffer.putLong(index, vendorSent);
        buffer.putLong(index + 8, received);
        buffer.putLong(index + 16, mapped);
        buffer.putLong(index + 24, cleansed);
        buffer.putLong(index + 32, sent);
        ring.commit(index);
    }

    @Override
    public void onQuoteStored(long feedSent, long read, long stored) {
        int index = ring.tryClaim(QUOTE_STORED, QUOTE_STORED_LENGTH);
        if (index < 0) {
            countLost();
            return;
        }
        buffer.putLong(index, feedSent);
        buffer.putLong(index + 8, read);
        buffer.putLong(index + 16, stored);
        ring.commit(index);
    }

    @Override
    public void onPriceSent(long newestReceived, long oldestReceived, long dirtySince, long taken, long aggregated,
                            long priced, long sent) {
        int index = ring.tryClaim(PRICE_SENT, PRICE_SENT_LENGTH);
        if (index < 0) {
            countLost();
            return;
        }
        buffer.putLong(index, newestReceived);
        buffer.putLong(index + 8, oldestReceived);
        buffer.putLong(index + 16, dirtySince);
        buffer.putLong(index + 24, taken);
        buffer.putLong(index + 32, aggregated);
        buffer.putLong(index + 40, priced);
        buffer.putLong(index + 48, sent);
        ring.commit(index);
    }

    private void countLost() {
        // There is one writer, so this needs no atomic read-modify-write.
        lost.setRelease(lost.getPlain() + 1);
    }

    /** Records lost since the start. Any thread may ask. */
    long lost() {
        return lost.getAcquire();
    }

    /** Hands the waiting records to the recorder, at most {@code limit} of them. Only for the observer thread. */
    int drain(int limit) {
        return ring.read(reader, limit);
    }

    private static void read(int type, DirectBuffer from, int index, StageRecorder recorder) {
        switch (type) {
            case QUOTE_SENT -> {
                long received = from.getLong(index + 8);
                long mapped = from.getLong(index + 16);
                long cleansed = from.getLong(index + 24);
                long sent = from.getLong(index + 32);
                recorder.record(Stage.VENDOR_HOP, received - from.getLong(index));
                recorder.record(Stage.MAP, mapped - received);
                recorder.record(Stage.CLEANSE, cleansed - mapped);
                recorder.record(Stage.FEED_PUBLISH, sent - cleansed);
                recorder.record(Stage.FEED_TOTAL, sent - received);
            }
            case QUOTE_STORED -> {
                long read = from.getLong(index + 8);
                recorder.record(Stage.ENGINE_HOP, read - from.getLong(index));
                recorder.record(Stage.STORE, from.getLong(index + 16) - read);
            }
            case PRICE_SENT -> {
                long taken = from.getLong(index + 24);
                long aggregated = from.getLong(index + 32);
                long priced = from.getLong(index + 40);
                long sent = from.getLong(index + 48);
                recorder.record(Stage.DIRTY_WAIT, taken - from.getLong(index + 16));
                recorder.record(Stage.AGGREGATE, aggregated - taken);
                recorder.record(Stage.PRICE, priced - aggregated);
                recorder.record(Stage.CLIENT_PUBLISH, sent - priced);
                recorder.record(Stage.TICK_TO_QUOTE, sent - from.getLong(index));
                recorder.record(Stage.QUOTE_AGE, sent - from.getLong(index + 8));
            }
            default -> throw new IllegalStateException("unknown record type: " + type);
        }
    }
}
