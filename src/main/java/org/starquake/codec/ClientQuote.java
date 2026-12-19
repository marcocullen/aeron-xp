package org.starquake.codec;

/**
 * What we show a client for one pair: a price per size, for the whole of that size. Mutable and pre-allocated. Only the
 * first {@link #bandCount} entries of each array are meaningful, and with none the client must stop trading on our last
 * quote.
 */
public final class ClientQuote {
    public static final int MAX_BANDS = 10;

    /** Counts the quotes this instance sent, so a jump means one was lost. Set when sent. */
    public long sequence;
    /** The instance's monotonic clock. Set when sent. */
    public long sendTimeNanos;
    /** The feed handler's monotonic clock, when it read the newest tick we have for the pair. 0 if there has been none. */
    public long newestReceiveTimeNanos;
    /** The vendor's clock, when it sent that same tick. */
    public long newestSourceTimeNanos;
    /**
     * How long the throttle chose to keep that tick back, as opposed to time we needed. A price sent again without a newer
     * tick was kept back since the last time too.
     */
    public long heldNanos;
    public int pairId;
    /** {@link org.starquake.refdata.ClientTier#id}. */
    public int tierId;
    /** The revision of the configuration it was priced with, so the desk can see when a change has reached clients. */
    public long configRevision;
    /** {@link SendReason#id}. */
    public int sendReason;

    public int bandCount;
    public final long[] volumes = new long[MAX_BANDS];
    public final long[] bids = new long[MAX_BANDS];
    public final long[] asks = new long[MAX_BANDS];
}
