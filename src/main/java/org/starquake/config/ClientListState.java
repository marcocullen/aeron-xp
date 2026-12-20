package org.starquake.config;

/** Which clients the control service or one instance has. Mutable and pre-allocated. */
public final class ClientListState {
    /** In place of an instance id. */
    public static final int CONTROL_SERVICE = 0;

    public int instanceId;
    public int clientCount;
    /** {@link ClientListDigest#value}. */
    public long digest;
    /** Whether it has had the whole list once, and so answers requests. The control service always has. */
    public boolean ready;

    /** Whether both have the same clients in the same revisions. */
    public boolean hasSameClients(ClientListState other) {
        return clientCount == other.clientCount && digest == other.digest;
    }
}
