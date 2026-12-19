package org.starquake.engine;

/**
 * Per slot, the times of the quotes that are not yet in any price we sent. They start again only once a price has gone
 * out, so a refused attempt, or one that threw, does not hide how long the client has been waiting.
 *
 * <p>Not thread safe. The times are meaningless for a slot with nothing unpriced.
 */
final class UnpricedTimes {
    private final boolean[] unpriced;
    private final long[] newestReceived;
    private final long[] oldestReceived;
    private final long[] dirtySince;

    UnpricedTimes(int slotCount) {
        unpriced = new boolean[slotCount];
        newestReceived = new long[slotCount];
        oldestReceived = new long[slotCount];
        dirtySince = new long[slotCount];
    }

    /**
     * @param received when the feed handler received the quote. Not always later than the one before: feeds interleave,
     *                 and a quote the feed handler could not send at once arrives behind newer ones
     */
    void add(int slot, long received, long stored) {
        if (!unpriced[slot]) {
            unpriced[slot] = true;
            newestReceived[slot] = received;
            oldestReceived[slot] = received;
            dirtySince[slot] = stored;
            return;
        }
        // Subtract, then compare: a monotonic clock may be negative or wrap.
        if (received - newestReceived[slot] > 0) {
            newestReceived[slot] = received;
        }
        if (received - oldestReceived[slot] < 0) {
            oldestReceived[slot] = received;
        }
    }

    void onPriceSent(int slot) {
        unpriced[slot] = false;
    }

    long newestReceived(int slot) {
        return newestReceived[slot];
    }

    long oldestReceived(int slot) {
        return oldestReceived[slot];
    }

    long dirtySince(int slot) {
        return dirtySince[slot];
    }
}
