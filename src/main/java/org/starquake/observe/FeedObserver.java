package org.starquake.observe;

/**
 * Told about each quote the feed handler sends. Called on the critical thread, so an implementation never blocks, throws
 * or allocates. All times are from one monotonic clock, except the vendor's.
 */
@FunctionalInterface
public interface FeedObserver {
    FeedObserver NONE = (vendorSent, received, mapped, cleansed, sent) -> { };

    /**
     * Only for a quote sent in the same call that read its tick. One that had to wait has no meaningful stage times.
     *
     * @param vendorSent when the vendor sent the tick, on the vendor's clock
     * @param received   when the tick was read
     * @param mapped     when it had been decoded and translated
     * @param cleansed   when it had been checked
     * @param sent       when the message had been committed
     */
    void onQuoteSent(long vendorSent, long received, long mapped, long cleansed, long sent);
}
