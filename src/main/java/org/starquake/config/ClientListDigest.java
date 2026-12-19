package org.starquake.config;

/**
 * Which clients somebody has and in what revision, in one number. Two sides with the same count and digest have the same
 * list, but for a chance of one in 2^64. The order in which the clients came makes no difference, and a change costs
 * the same however many there are.
 *
 * <p>Not thread safe. Allocates nothing.
 */
public final class ClientListDigest {
    private int clientCount;
    private long value;

    /** @param previousRevision what there was for this client until now, or 0 if it is new */
    public void onRecord(int clientId, long previousRevision, long revision) {
        if (previousRevision == 0) {
            clientCount++;
        } else {
            value -= mix(clientId, previousRevision);
        }
        value += mix(clientId, revision);
    }

    public int clientCount() {
        return clientCount;
    }

    public long value() {
        return value;
    }

    /** Spreads every bit of both over the whole number, or differences could cancel out in the sum. */
    private static long mix(int clientId, long revision) {
        return scramble(scramble(clientId) ^ revision);
    }

    /** The finalizer of SplitMix64. */
    private static long scramble(long bits) {
        bits += 0x9E3779B97F4A7C15L;
        bits = (bits ^ bits >>> 30) * 0xBF58476D1CE4E5B9L;
        bits = (bits ^ bits >>> 27) * 0x94D049BB133111EBL;
        return bits ^ bits >>> 31;
    }
}
