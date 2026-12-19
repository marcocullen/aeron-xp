package org.starquake.observe;

/**
 * Told about each quote the engine stores and each price it sends. Called on the critical thread, so an implementation
 * never blocks, throws or allocates. All times are from one monotonic clock, and the feed handler's are comparable only if
 * it runs on the same machine.
 */
public interface EngineObserver {
    EngineObserver NONE = new EngineObserver() {
        @Override
        public void onQuoteStored(long feedSent, long read, long stored) {
        }

        @Override
        public void onPriceSent(long newestReceived, long oldestReceived, long dirtySince, long taken, long aggregated,
                                long priced, long sent) {
        }
    };

    /**
     * @param feedSent when the feed handler sent the quote
     * @param read     when the engine read it
     * @param stored   when it had been decoded and stored
     */
    void onQuoteStored(long feedSent, long read, long stored);

    /**
     * Only for a price that was sent. If an attempt is refused, the first three times carry over to the next attempt, so
     * the delay is not hidden.
     *
     * @param newestReceived when the feed handler received the newest quote folded into this price
     * @param oldestReceived the same for the oldest quote not yet in any earlier price
     * @param dirtySince     when the pair first had something new to price
     * @param taken          when its turn came
     * @param aggregated     when the book had been built
     * @param priced         when the client price had been worked out
     * @param sent           when the message had been committed
     */
    void onPriceSent(long newestReceived, long oldestReceived, long dirtySince, long taken, long aggregated, long priced,
                     long sent);
}
