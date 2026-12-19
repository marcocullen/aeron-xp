package org.starquake.engine;

import com.lmax.disruptor.BusySpinWaitStrategy;
import com.lmax.disruptor.EventPoller;
import com.lmax.disruptor.InsufficientCapacityException;
import com.lmax.disruptor.RingBuffer;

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
    // A field, so that draining allocates nothing.
    private final EventPoller.Handler<PairUpdated> onEvent = this::onEvent;

    private PairHandler handler;
    private int limit;
    private int drained;

    public ConflatingRing(int slotCount) {
        // Busy spin, because nobody blocks on this ring and the blocking strategies take a lock on publish.
        ring = RingBuffer.createSingleProducer(PairUpdated::new, capacity(slotCount), new BusySpinWaitStrategy());
        poller = ring.newPoller();
        ring.addGatingSequences(poller.getSequence());
        pending = new int[slotCount * STRIDE];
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
        // A full fence, paired with the one in onEvent. With anything weaker the check could move ahead of the book
        // write, see a flag the consumer is about to clear, and the update would never be announced.
        if ((int) PENDING.compareAndExchange(pending, slot * STRIDE, 0, 1) != 0) {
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
     * Hands up to {@code maxSlots} changed slots to {@code handler}.
     *
     * @return how many were handed over
     */
    public int drain(PairHandler handler, int maxSlots) {
        this.handler = handler;
        this.limit = maxSlots;
        this.drained = 0;
        try {
            poller.poll(onEvent);
        } catch (Exception e) {
            throw new IllegalStateException("draining the conflating ring failed", e);
        }
        return drained;
    }

    private boolean onEvent(PairUpdated event, long sequence, boolean endOfBatch) {
        int slot = event.slot;
        // Clear before the book is read, so a write that lands during the read announces itself again.
        PENDING.getAndSet(pending, slot * STRIDE, 0);
        handler.onPairUpdated(slot);
        return ++drained < limit;
    }
}
