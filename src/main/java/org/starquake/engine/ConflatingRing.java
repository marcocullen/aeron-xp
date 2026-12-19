package org.starquake.engine;

import com.lmax.disruptor.BusySpinWaitStrategy;
import com.lmax.disruptor.EventPoller;
import com.lmax.disruptor.InsufficientCapacityException;
import com.lmax.disruptor.RingBuffer;
import org.agrona.LangUtil;

import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;

/**
 * Tells one consumer which slots have changed. A slot already waiting is not queued again, so a slow consumer sees each
 * pair once and reads its latest book.
 *
 * <p>One producer thread and one consumer thread.
 */
public final class ConflatingRing {
    private static final VarHandle PENDING = MethodHandles.arrayElementVarHandle(int[].class);
    // 32 ints is 128 bytes: one flag per cache line pair.
    private static final int STRIDE = 32;

    private final RingBuffer<PairUpdated> ring;
    private final EventPoller<PairUpdated> poller;
    private final int[] pending;
    private final Consumer consumer;

    public ConflatingRing(int slotCount) {
        // Busy spin, because nobody blocks on this ring and the blocking strategies take a lock on publish.
        ring = RingBuffer.createSingleProducer(PairUpdated::new, capacity(slotCount), new BusySpinWaitStrategy());
        poller = ring.newPoller();
        ring.addGatingSequences(poller.getSequence());
        pending = new int[(slotCount + 1) * STRIDE];
        consumer = new Consumer(pending);
    }

    // Skips the first stride, which shares a cache line with the array length that every access reads.
    private static int index(int slot) {
        return (slot + 1) * STRIDE;
    }

    /**
     * Twice the slot count. The poller frees entries only at the end of a batch, so a batch of every slot can still be
     * held while every slot is queued again.
     */
    static int capacity(int slotCount) {
        int needed = 2 * slotCount;
        int powerOfTwo = Integer.highestOneBit(needed);
        return powerOfTwo == needed ? needed : powerOfTwo << 1;
    }

    /**
     * Call after the slot's new book has been written.
     *
     * @return true if the slot was queued, false if it was already waiting and this update rides along with it
     */
    public boolean publish(int slot) {
        // Always a write, even when the flag is already set. The consumer's getAndSet then reads what we wrote, which
        // guarantees it sees the book. A failed compareAndExchange is only a read and guarantees nothing to the
        // consumer, so the last update could be lost.
        if ((int) PENDING.getAndSet(pending, index(slot), 1) != 0) {
            return false;
        }
        long sequence;
        try {
            sequence = ring.tryNext();
        } catch (InsufficientCapacityException e) {
            // Cannot happen by construction, so it is our bug. Fail rather than spin, as next() would.
            throw new IllegalStateException("conflating ring is full", e);
        }
        ring.get(sequence).slot = slot;
        ring.publish(sequence);
        return true;
    }

    /**
     * Hands up to {@code maxSlots} changed slots to {@code handler}. If the handler throws, its slot counts as consumed,
     * the batch stops there, and the exception is rethrown once the ring is in order. The slot is not retried: the
     * pair's next quote announces it again.
     *
     * @return how many were handed over
     */
    public int drain(PairHandler handler, int maxSlots) {
        consumer.start(handler, maxSlots);
        try {
            poller.poll(consumer);
        } catch (Exception e) {
            throw new IllegalStateException("draining the conflating ring failed", e);
        }
        return consumer.finish();
    }

    // The consumer writes its state on every event and the producer reads this ring's fields on every publish, so the
    // state lives in an object of its own with 128 bytes either side. A superclass's fields are laid out first, which is
    // what keeps the padding where it is put.
    @SuppressWarnings("unused")
    private abstract static class PadBefore {
        long p1, p2, p3, p4, p5, p6, p7, p8;
        long p9, p10, p11, p12, p13, p14, p15, p16;
    }

    private abstract static class ConsumerState extends PadBefore {
        PairHandler handler;
        Throwable failure;
        int limit;
        int drained;
    }

    @SuppressWarnings("unused")
    private abstract static class PadAfter extends ConsumerState {
        long q1, q2, q3, q4, q5, q6, q7, q8;
        long q9, q10, q11, q12, q13, q14, q15, q16;
    }

    private static final class Consumer extends PadAfter implements EventPoller.Handler<PairUpdated> {
        private final int[] pending;

        Consumer(int[] pending) {
            this.pending = pending;
        }

        void start(PairHandler handler, int limit) {
            this.handler = handler;
            this.limit = limit;
            this.drained = 0;
        }

        @Override
        public boolean onEvent(PairUpdated event, long sequence, boolean endOfBatch) {
            int slot = event.slot;
            drained++;
            // Clear before the book is read, so a write that lands during the read announces itself again.
            PENDING.getAndSet(pending, index(slot), 0);
            try {
                handler.onPairUpdated(slot);
            } catch (Throwable t) {
                // Thrown from here, the poller would keep this entry while the slot could be queued again, and repeated
                // failures would fill the ring.
                failure = t;
                return false;
            }
            return drained < limit;
        }

        int finish() {
            if (failure != null) {
                Throwable thrown = failure;
                failure = null;
                LangUtil.rethrowUnchecked(thrown);
            }
            return drained;
        }
    }
}
