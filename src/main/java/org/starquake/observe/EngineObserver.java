package org.starquake.observe;

/**
 * Told about each quote the engine stores, each book it builds and each price it sends. Called on the critical thread, so
 * an implementation never blocks, throws or allocates. All times are from one monotonic clock, and the feed handler's are
 * comparable only if it runs on the same machine.
 */
public interface EngineObserver {
    /**
     * For {@code heldSince}, when the throttle did not hold back what made us send the price. No clock ever returns it.
     */
    long NOT_HELD = Long.MIN_VALUE;

    EngineObserver NONE = new EngineObserver() {
        @Override
        public void onQuoteStored(long feedSent, long read, long stored) {
        }

        @Override
        public void onBookBuilt(long dueSince, long taken, long aggregated) {
        }

        @Override
        public void onPriceSent(long newestReceived, long oldestReceived, long heldSince, long started, long priced,
                                long sent) {
        }
    };

    /**
     * @param feedSent when the feed handler sent the quote
     * @param read     when the engine read it
     * @param stored   when it had been decoded and stored
     */
    void onQuoteStored(long feedSent, long read, long stored);

    /**
     * Once for each book that quotes caused, however many tiers are then priced from it. Not for one whose every price was
     * refused: its wait carries over to the next.
     *
     * @param dueSince   when the pair first had something new to price, or when the throttle was due to let go of a price
     * @param taken      when its turn came
     * @param aggregated when the book had been built
     */
    void onBookBuilt(long dueSince, long taken, long aggregated);

    /**
     * Once for each tier, and only for a price that was sent because of a quote: not for one sent because the desk changed
     * something, or as a refresh, since no tick's speed can be read from those. If an attempt is refused, the first three
     * times carry over to the next attempt, so the delay is not hidden.
     *
     * @param newestReceived when the feed handler received the newest quote folded into this price
     * @param oldestReceived the same for the oldest quote not yet in any earlier price to this tier
     * @param heldSince      when the throttle first held back a change that is in this price, or {@link #NOT_HELD}. Also
     *                       {@code NOT_HELD} for a breakout sent in the turn that first saw the move, whatever smaller
     *                       changes were held before it. One that had to wait for the floor was held. So was one
     *                       that was refused, since the first attempt
     * @param started        when work on this tier's price began
     * @param priced         when the client price had been worked out
     * @param sent           when the message had been committed
     */
    void onPriceSent(long newestReceived, long oldestReceived, long heldSince, long started, long priced, long sent);
}
