package org.starquake.observe;

/**
 * Told about each price an RFQ instance stores and each answer it sends. Called on its service thread, so an implementation
 * never blocks, throws or allocates. All times are from one monotonic clock.
 */
public interface RfqObserver {
    /** For {@code stored}, when there is no price in the answer. No clock ever returns it. */
    long NO_PRICE = Long.MIN_VALUE;

    RfqObserver NONE = new RfqObserver() {
        @Override
        public void onPriceStored(long engineSent, long stored) {
        }

        @Override
        public void onAnswerSent(long stored, long started, long sent) {
        }
    };

    /** Only if the engine's clock compares with ours. */
    void onPriceStored(long engineSent, long stored);

    /**
     * Once for each answer that went out, whatever its status.
     *
     * @param stored  when the best match in it was stored, or {@link #NO_PRICE}
     * @param started when work on the request began
     * @param sent    the time of sending that the answer itself carries
     */
    void onAnswerSent(long stored, long started, long sent);
}
