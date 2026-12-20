package org.starquake.rfq;

/**
 * Asks for quotes: picks an instance, keeps to it, and moves on to the next one if it fails.
 * {@link AeronRfqClient} does it. The simulator and the gateway of the page use it.
 *
 * <p>One thread owns it and calls everything, and is the one the listener hears from. It never waits.
 */
public interface RfqClient extends AutoCloseable {
    /** In place of a ticket: no instance is connected, or as many requests as there is room for are waiting already. */
    long NOT_SENT = -1;

    /** Hears exactly one of these for each ticket. */
    interface Listener {
        /**
         * The last attempt counts. So a {@link RfqStatus#NOT_READY} is heard only if it came from the last instance that could
         * be asked.
         *
         * @param ticket         from {@link #ask}
         * @param answer         reused, so read it before returning
         * @param receivedNanos  when it was read, on the client's clock
         * @param roundTripNanos from when the request that was answered was sent until then. If it was asked again, the
         *                       first attempt is not in it
         * @param attempts       1, or 2 if another instance had to be asked
         */
        void onAnswer(long ticket, RfqAnswer answer, long receivedNanos, long roundTripNanos, int attempts);

        /**
         * Nobody has answered in time, and nobody will be asked again. An answer that still comes is dropped.
         *
         * @param attempts 1 if there was no other instance to ask, else 2
         */
        void onNoAnswer(long ticket, int attempts);
    }

    /**
     * Sends a request.
     *
     * @param request copied. Its {@link RfqRequest#requestId} is ignored: the client numbers its own, as a second attempt
     *                needs a new one
     * @return the number that the listener will hear, or {@link #NOT_SENT}, in which case it hears nothing
     */
    long ask(RfqRequest request);

    /** Reads answers and looks for requests that have waited too long. Call it all the time. @return 0 if it was idle */
    int doWork();

    /** Those still waiting hear nothing more. */
    @Override
    void close();
}
