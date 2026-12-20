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
final class ObservationRing implements FeedObserver, EngineObserver, RfqObserver {
    /** Receives the stages, on the observer thread. */
    @FunctionalInterface
    interface StageRecorder {
        void record(Stage stage, long nanos);
    }

    private static final int QUOTE_SENT = 1;
    private static final int QUOTE_STORED = 2;
    private static final int PRICE_SENT = 3;
    private static final int BOOK_BUILT = 4;
    private static final int RFQ_PRICE_STORED = 5;
    private static final int RFQ_ANSWER_SENT = 6;

    private static final int QUOTE_SENT_LENGTH = 5 * BitUtil.SIZE_OF_LONG;
    private static final int QUOTE_STORED_LENGTH = 3 * BitUtil.SIZE_OF_LONG;
    private static final int PRICE_SENT_LENGTH = 6 * BitUtil.SIZE_OF_LONG;
    private static final int BOOK_BUILT_LENGTH = 3 * BitUtil.SIZE_OF_LONG;
    private static final int RFQ_PRICE_STORED_LENGTH = 2 * BitUtil.SIZE_OF_LONG;
    private static final int RFQ_ANSWER_SENT_LENGTH = 3 * BitUtil.SIZE_OF_LONG;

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
    public void onBookBuilt(long dueSince, long taken, long aggregated) {
        int index = ring.tryClaim(BOOK_BUILT, BOOK_BUILT_LENGTH);
        if (index < 0) {
            countLost();
            return;
        }
        buffer.putLong(index, dueSince);
        buffer.putLong(index + 8, taken);
        buffer.putLong(index + 16, aggregated);
        ring.commit(index);
    }

    @Override
    public void onPriceSent(long newestReceived, long oldestReceived, long heldSince, long started, long priced,
                            long sent) {
        int index = ring.tryClaim(PRICE_SENT, PRICE_SENT_LENGTH);
        if (index < 0) {
            countLost();
            return;
        }
        buffer.putLong(index, newestReceived);
        buffer.putLong(index + 8, oldestReceived);
        buffer.putLong(index + 16, heldSince);
        buffer.putLong(index + 24, started);
        buffer.putLong(index + 32, priced);
        buffer.putLong(index + 40, sent);
        ring.commit(index);
    }

    @Override
    public void onPriceStored(long engineSent, long stored) {
        int index = ring.tryClaim(RFQ_PRICE_STORED, RFQ_PRICE_STORED_LENGTH);
        if (index < 0) {
            countLost();
            return;
        }
        buffer.putLong(index, engineSent);
        buffer.putLong(index + 8, stored);
        ring.commit(index);
    }

    @Override
    public void onAnswerSent(long stored, long started, long sent) {
        int index = ring.tryClaim(RFQ_ANSWER_SENT, RFQ_ANSWER_SENT_LENGTH);
        if (index < 0) {
            countLost();
            return;
        }
        buffer.putLong(index, stored);
        buffer.putLong(index + 8, started);
        buffer.putLong(index + 16, sent);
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
                long heldSince = from.getLong(index + 16);
                long started = from.getLong(index + 24);
                long priced = from.getLong(index + 32);
                long sent = from.getLong(index + 40);
                recorder.record(Stage.PRICE, priced - started);
                recorder.record(Stage.CLIENT_PUBLISH, sent - priced);
                if (heldSince == NOT_HELD) {
                    recorder.record(Stage.TICK_TO_QUOTE, sent - from.getLong(index));
                } else {
                    // We chose to wait, so this would say nothing about how fast we are.
                    recorder.record(Stage.THROTTLE_HOLD, started - heldSince);
                }
                recorder.record(Stage.QUOTE_AGE, sent - from.getLong(index + 8));
            }
            case BOOK_BUILT -> {
                long taken = from.getLong(index + 8);
                recorder.record(Stage.DIRTY_WAIT, taken - from.getLong(index));
                recorder.record(Stage.AGGREGATE, from.getLong(index + 16) - taken);
            }
            case RFQ_PRICE_STORED -> recorder.record(Stage.RFQ_HOP, from.getLong(index + 8) - from.getLong(index));
            case RFQ_ANSWER_SENT -> {
                long stored = from.getLong(index);
                long started = from.getLong(index + 8);
                if (stored != NO_PRICE) {
                    recorder.record(Stage.RFQ_SHELF, started - stored);
                }
                recorder.record(Stage.RFQ_ANSWER, from.getLong(index + 16) - started);
            }
            default -> throw new IllegalStateException("unknown record type: " + type);
        }
    }
}
