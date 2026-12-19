package org.starquake.engine;

/**
 * The slots whose quotes have changed since they were last priced, oldest change first. A slot that is already waiting
 * is not added again, so a burst for one pair is priced once. This is where conflation happens.
 *
 * <p>Not thread safe: marked and taken by the same thread.
 */
final class DirtyPairs {
    static final int NONE = -1;

    // Each slot is queued at most once, so one entry per slot is enough and the queue can never overflow.
    private final int[] queue;
    private final boolean[] waiting;
    private int head;
    private int size;

    DirtyPairs(int slotCount) {
        queue = new int[slotCount];
        waiting = new boolean[slotCount];
    }

    /** @return true if the slot was added, false if it was already waiting */
    boolean mark(int slot) {
        if (waiting[slot]) {
            return false;
        }
        waiting[slot] = true;
        int tail = head + size;
        queue[tail < queue.length ? tail : tail - queue.length] = slot;
        size++;
        return true;
    }

    /** Takes the slot that has waited longest, or {@link #NONE}. */
    int take() {
        if (size == 0) {
            return NONE;
        }
        int slot = queue[head];
        head = head + 1 < queue.length ? head + 1 : 0;
        size--;
        waiting[slot] = false;
        return slot;
    }
}
