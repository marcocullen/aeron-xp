package org.starquake.config;

/** The streams that clients and their overlays travel on. */
public final class ClientStreams {
    /** From the control service, on the channel of the tier settings: {@link ClientRecord} and {@link ClientListState}. */
    public static final int RECORDS_STREAM_ID = 4002;
    /** From each RFQ instance to the control service: {@link ClientListState}. */
    public static final int INSTANCES_STREAM_ID = 4003;

    private ClientStreams() {
    }
}
