package org.starquake.rfq;

/**
 * Our answer to one request. Mutable and pre-allocated. Only the first {@link #matchCount} entries of each array are
 * meaningful, best first, and there are none unless the status is {@link RfqStatus#QUOTED}.
 *
 * <p>All times are from monotonic clocks, and those of other processes compare with each other only on one machine. One that
 * does not is {@link #UNKNOWN_TIME}.
 */
public final class RfqAnswer {
    public static final int MAX_MATCHES = 10;
    /** Never a real time: a monotonic clock would have to run for centuries to come by it. */
    public static final long UNKNOWN_TIME = Long.MIN_VALUE;

    /** Echoed. */
    public long requestId;
    /** Echoed. */
    public int clientId;
    public int instanceId;
    /** {@link RfqStatus#id}. */
    public int status;
    /** {@link RfqReason#id}. */
    public int reason;
    /** Of the client's record that it was priced with, or 0 if there is none. */
    public long clientRevision;
    /** The instance's clock when it began on the request, and when it sent this. */
    public long startTimeNanos;
    public long sendTimeNanos;

    public int matchCount;
    public final int[] pairIds = new int[MAX_MATCHES];
    /** The size band. The price is for any amount up to this. */
    public final long[] volumes = new long[MAX_MATCHES];
    public final long[] bids = new long[MAX_MATCHES];
    public final long[] asks = new long[MAX_MATCHES];
    /** {@link org.starquake.codec.ClientQuote#sequence} and {@code configRevision} of the quote it came from. */
    public final long[] quoteSequences = new long[MAX_MATCHES];
    public final long[] configRevisions = new long[MAX_MATCHES];
    /** When the vendor sent the newest tick in the price, and the feed handler read it. */
    public final long[] newestSourceTimeNanos = new long[MAX_MATCHES];
    public final long[] newestReceiveTimeNanos = new long[MAX_MATCHES];
    /** When the engine sent the quote. */
    public final long[] quoteSendTimeNanos = new long[MAX_MATCHES];
    /** When this instance stored it, on the clock of {@link #startTimeNanos}. Never unknown. */
    public final long[] storeTimeNanos = new long[MAX_MATCHES];
    /** {@link org.starquake.codec.ClientQuote#heldNanos}. */
    public final long[] heldNanos = new long[MAX_MATCHES];
}
