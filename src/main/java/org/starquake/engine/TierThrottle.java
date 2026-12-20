package org.starquake.engine;

import org.starquake.codec.SendReason;
import org.starquake.config.TierConfig;

import java.util.Arrays;
import java.util.concurrent.TimeUnit;

/**
 * Decides when a cell, one pair for one tier, is sent a price. The rules and their order are in docs/CONTROL.md,
 * section 5.
 *
 * <p>For each visit to a cell, call {@link #decide}. If it gives a reason, try to send, then report back with
 * {@link #onSent} or {@link #onRefused}. After that {@link #nextVisit} says when to come back, even if no quote
 * arrives.
 *
 * <p>Times are from a monotonic clock, which may be negative or wrap. So they are subtracted, and the difference
 * compared.
 *
 * <p>Not thread safe. Allocates nothing after construction.
 */
final class TierThrottle {
    /** With nothing sent for this long, the last price is repeated. */
    static final long REFRESH_NANOS = TimeUnit.SECONDS.toNanos(1);
    static final long RETRY_NANOS = TimeUnit.MILLISECONDS.toNanos(1);
    /** In place of a mid, when the book has no price. */
    static final long NO_MID = 0;

    private static final long NANOS_PER_MICRO = 1_000;
    /** Thousandths of a basis point in the whole. */
    private static final long MILLI_BPS = 10_000_000;

    private final boolean[] configChanged;
    private final boolean[] somethingChanged;
    /** When the next ordinary price may go. */
    private final long[] due;
    private final long[] nextVisit;
    /** The last attempt was refused, so there is no other before {@link #nextVisit}. */
    private final boolean[] refused;
    private final boolean[] holding;
    /** An earlier look saw a move big enough for a breakout. It was too soon after the last price, or refused. */
    private final boolean[] moveSeen;

    // About the last quote sent.
    private final long[] sentAt;
    private final long[] sentMid;
    private final int[] sentBands;

    TierThrottle(int cellCount) {
        configChanged = new boolean[cellCount];
        somethingChanged = new boolean[cellCount];
        due = new long[cellCount];
        nextVisit = new long[cellCount];
        refused = new boolean[cellCount];
        holding = new boolean[cellCount];
        moveSeen = new boolean[cellCount];
        sentAt = new long[cellCount];
        sentMid = new long[cellCount];
        sentBands = new int[cellCount];
        // A cell's first price is always sent because it was configured. Until then the times above mean nothing, and
        // this rule comes before all that read them.
        Arrays.fill(configChanged, true);
    }

    void onConfigChanged(int cell) {
        configChanged[cell] = true;
    }

    /** A quote for the cell's pair was stored or withdrawn. */
    void onQuoteChanged(int cell) {
        somethingChanged[cell] = true;
    }

    /**
     * @param mid   of the market, before skew, or {@link #NO_MID}. In any unit, as long as it is always the same one
     * @param bands the bands a quote built now would show, as {@link TierPricer#price} returns them
     * @return why a quote must be sent now, or null to hold
     */
    SendReason decide(int cell, TierConfig config, long mid, int bands, long now) {
        holding[cell] = false;
        if (refused[cell] && now - nextVisit[cell] < 0) {
            return null;
        }
        refused[cell] = false;

        if (configChanged[cell]) {
            return SendReason.CONFIG;
        }
        if ((sentBands[cell] & ~bands) != 0) {
            return SendReason.WITHDRAWAL;
        }
        // A client that has been told to stop does not need to hear that nothing has changed.
        boolean waiting = somethingChanged[cell] && (sentBands[cell] | bands) != 0;
        boolean isDue = now - due[cell] >= 0;
        if (waiting && isDue) {
            return SendReason.INTERVAL;
        }
        boolean brokenOut = waiting && hasBrokenOut(sentMid[cell], mid, config.breakoutMilliBps);
        if (brokenOut && now - sentAt[cell] >= config.breakoutFloorMicros * NANOS_PER_MICRO) {
            return SendReason.BREAKOUT;
        }
        moveSeen[cell] = brokenOut;
        long refreshAt = sentAt[cell] + REFRESH_NANOS;
        if (isDue && now - refreshAt >= 0) {
            return SendReason.REFRESH;
        }

        holding[cell] = waiting;
        nextVisit[cell] = waiting ? due[cell] : later(due[cell], refreshAt);
        return null;
    }

    /** Whether the last {@link #decide} held back a change because its interval is not over. */
    boolean isHolding(int cell) {
        return holding[cell];
    }

    /** For a {@link SendReason#BREAKOUT}: whether an earlier look saw the move too, so that the price is late. */
    boolean hadSeenMove(int cell) {
        return moveSeen[cell];
    }

    /** Whether the last {@link #decide} gave no reason only because it is too soon after a refusal. */
    boolean isRetryPending(int cell) {
        return refused[cell];
    }

    /**
     * Since when the rules would have let a price go that {@link #decide} gave this reason for. Not after {@code now}: if it
     * is earlier, we are late.
     */
    long freeSince(int cell, TierConfig config, SendReason reason, long now) {
        return switch (reason) {
            case INTERVAL -> due[cell];
            case REFRESH -> later(due[cell], sentAt[cell] + REFRESH_NANOS);
            // One that an earlier look saw had only the floor to wait for. Nobody comes back just for that, so it may go late.
            case BREAKOUT -> moveSeen[cell] ? sentAt[cell] + config.breakoutFloorMicros * NANOS_PER_MICRO : now;
            case CONFIG, WITHDRAWAL -> now;
        };
    }

    void onSent(int cell, TierConfig config, SendReason reason, long mid, int bands, long now) {
        configChanged[cell] = false;
        somethingChanged[cell] = false;
        moveSeen[cell] = false;
        sentAt[cell] = now;
        sentMid[cell] = mid;
        sentBands[cell] = bands;

        long interval = config.intervalMicros * NANOS_PER_MICRO;
        // Counted from the beat and not from now, or every small delay would be added to the next.
        long nextBeat = due[cell] + interval;
        boolean keepsTheBeat = reason == SendReason.INTERVAL && now - nextBeat < 0;
        due[cell] = keepsTheBeat ? nextBeat : now + interval;
        nextVisit[cell] = later(due[cell], now + REFRESH_NANOS);
    }

    /** Everything is kept, so the next attempt is decided as if this one had never been made. */
    void onRefused(int cell, long now) {
        // Until the next attempt no move is looked at, so a breakout then may not be a new one.
        moveSeen[cell] = true;
        refused[cell] = true;
        nextVisit[cell] = now + RETRY_NANOS;
    }

    /** When something may have to be sent even if no quote arrives. Only meaningful after a visit. */
    long nextVisit(int cell) {
        return nextVisit[cell];
    }

    /**
     * Whether {@code |to - from| / from >= milliBps / 10,000,000}, as a product on each side. That needs no
     * division, but for a yen pair the left side can pass 1e17, and a wild price would overflow a long. So both are
     * compared in 128 bits.
     */
    static boolean hasBrokenOut(long from, long to, int milliBps) {
        if (milliBps == 0 || from == NO_MID || to == NO_MID) {
            return false;
        }
        long move = Math.abs(to - from);
        long moveHigh = Math.multiplyHigh(move, MILLI_BPS);
        long limitHigh = Math.multiplyHigh(from, (long) milliBps);
        return moveHigh > limitHigh || moveHigh == limitHigh
                && Long.compareUnsigned(move * MILLI_BPS, from * milliBps) >= 0;
    }

    private static long later(long a, long b) {
        return a - b > 0 ? a : b;
    }
}
