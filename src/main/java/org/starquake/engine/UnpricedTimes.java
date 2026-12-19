package org.starquake.engine;

import org.starquake.observe.EngineObserver;

/**
 * The times of quotes that are not yet in a price, for the observer. A cell is one pair for one tier. Each cell has its
 * own times, because the same quote reaches one tier at once and another after a wait. They start again only once a
 * price has gone out, so a refused attempt, or one that threw, does not hide how long the client has been waiting.
 *
 * <p>The book is built once for all tiers, so how long it waited for its turn is kept per slot.
 *
 * <p>Not thread safe.
 */
final class UnpricedTimes {
    // By cell.
    private final boolean[] unpriced;
    private final long[] newestReceived;
    private final long[] oldestReceived;
    private final boolean[] held;
    private final long[] heldSince;

    // By slot.
    private final boolean[] bookDue;
    private final long[] bookDueSince;

    UnpricedTimes(int slotCount, int cellCount) {
        unpriced = new boolean[cellCount];
        newestReceived = new long[cellCount];
        oldestReceived = new long[cellCount];
        held = new boolean[cellCount];
        heldSince = new long[cellCount];
        bookDue = new boolean[slotCount];
        bookDueSince = new long[slotCount];
    }

    /**
     * @param received when the feed handler received the quote. Not always later than the one before: feeds interleave,
     *                 and a quote the feed handler could not send at once arrives behind newer ones
     */
    void onQuote(int cell, long received) {
        if (!unpriced[cell]) {
            unpriced[cell] = true;
            newestReceived[cell] = received;
            oldestReceived[cell] = received;
            return;
        }
        // Subtract, then compare: a monotonic clock may be negative or wrap.
        if (received - newestReceived[cell] > 0) {
            newestReceived[cell] = received;
        }
        if (received - oldestReceived[cell] < 0) {
            oldestReceived[cell] = received;
        }
    }

    /** The throttle holds back what is unpriced. Only the first time counts. */
    void onHeld(int cell, long now) {
        if (!held[cell]) {
            held[cell] = true;
            heldSince[cell] = now;
        }
    }

    /** From now on this is when the wait began, whatever was held before. */
    void holdFrom(int cell, long now) {
        held[cell] = true;
        heldSince[cell] = now;
    }

    void onPriceSent(int cell) {
        unpriced[cell] = false;
        held[cell] = false;
    }

    /** Stays what it was after a price is sent, as that is still the newest quote we have. 0 if there has been none. */
    long newestReceived(int cell) {
        return newestReceived[cell];
    }

    /** Only meaningful with a quote that is not yet in a price. */
    long oldestReceived(int cell) {
        return oldestReceived[cell];
    }

    long heldSince(int cell) {
        return held[cell] ? heldSince[cell] : EngineObserver.NOT_HELD;
    }

    /** There is a reason to build the slot's book since {@code time}. The earliest one counts. */
    void onBookDue(int slot, long time) {
        if (!bookDue[slot] || time - bookDueSince[slot] < 0) {
            bookDue[slot] = true;
            bookDueSince[slot] = time;
        }
    }

    void onBookReported(int slot) {
        bookDue[slot] = false;
    }

    boolean isBookDue(int slot) {
        return bookDue[slot];
    }

    /** Only meaningful while {@link #isBookDue}. */
    long bookDueSince(int slot) {
        return bookDueSince[slot];
    }
}
