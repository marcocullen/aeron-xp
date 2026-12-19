package org.starquake.codec;

/** Why a client quote was sent when it was. The ids go on the wire, so never reuse or change one. */
public enum SendReason {
    /** Its interval was over. Also for the first change after a quiet spell, which waits for nothing. */
    INTERVAL(1),
    /** The mid had moved far enough to skip the wait. */
    BREAKOUT(2),
    /** The desk changed something. */
    CONFIG(3),
    /** A band the client was shown is gone. */
    WITHDRAWAL(4),
    /** Nothing new, but the client had heard nothing for a while. It also tells a late joiner where things stand. */
    REFRESH(5);

    public final int id;

    SendReason(int id) {
        this.id = id;
    }
}
