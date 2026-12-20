package org.starquake.engine;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.starquake.codec.SendReason;
import org.starquake.config.TierConfig;
import org.starquake.refdata.ClientTier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.starquake.codec.SendReason.BREAKOUT;
import static org.starquake.codec.SendReason.CONFIG;
import static org.starquake.codec.SendReason.INTERVAL;
import static org.starquake.codec.SendReason.REFRESH;
import static org.starquake.codec.SendReason.WITHDRAWAL;

/** Docs/CONTROL.md, section 5. Times are in microseconds since the cell's first price. */
class TierThrottleTest {
    private static final int CELL = 1;
    private static final int BOTH = 0b11;
    private static final int SMALL = 0b01;
    private static final int NONE = 0;
    private static final long MID = 1_000_000_000;
    private static final long SECOND = 1_000_000;
    /** The clock wraps 50 ms into every test. */
    private static final long START = Long.MAX_VALUE - 50_000_000;

    private final TierThrottle throttle = new TierThrottle(3);
    private final TierConfig config = FakeConfigs.open(1, ClientTier.GOLD);
    private long mid = MID;

    @BeforeEach
    void configureAndSendTheFirst() {
        config.intervalMicros = 100;
        assertEquals(CONFIG, visit(0, BOTH));
    }

    @Test
    void holdsAChangeUntilTheIntervalIsOver() {
        throttle.onQuoteChanged(CELL);

        assertNull(visit(99, BOTH));
        assertTrue(throttle.isHolding(CELL));
        assertEquals(nanos(100), throttle.nextVisit(CELL));
        assertEquals(INTERVAL, visit(100, BOTH));
        assertFalse(throttle.isHolding(CELL));
    }

    @Test
    void sendsNothingWhenNothingChangedUntilItIsTimeToRefresh() {
        assertNull(visit(150, BOTH));
        assertFalse(throttle.isHolding(CELL));
        assertEquals(nanos(SECOND), throttle.nextVisit(CELL));
        assertNull(visit(SECOND - 1, BOTH));
        assertEquals(REFRESH, visit(SECOND, BOTH));
        assertNull(visit(SECOND + 100, BOTH));
        assertEquals(REFRESH, visit(2 * SECOND, BOTH));
    }

    @Test
    void aRefreshWaitsForAnIntervalLongerThanASecond() {
        config.intervalMicros = (int) (3 * SECOND);
        throttle.onConfigChanged(CELL);
        assertEquals(CONFIG, visit(10, BOTH));

        assertNull(visit(SECOND + 10, BOTH));
        assertEquals(nanos(3 * SECOND + 10), throttle.nextVisit(CELL));
        assertEquals(REFRESH, visit(3 * SECOND + 10, BOTH));
    }

    @Test
    void theBeatDoesNotMoveWhenAPriceIsLate() {
        assertEquals(INTERVAL, change(130, BOTH));
        assertNull(change(199, BOTH));
        assertEquals(INTERVAL, visit(200, BOTH));
        assertNull(change(299, BOTH));
        assertEquals(INTERVAL, visit(300, BOTH));
    }

    @Test
    void missedBeatsAreSkippedNotMadeUpFor() {
        assertEquals(INTERVAL, change(570, BOTH));
        assertNull(change(669, BOTH));
        assertEquals(INTERVAL, visit(670, BOTH));
    }

    @Test
    void aBeatMissedByExactlyOneIntervalIsSkippedToo() {
        assertEquals(INTERVAL, change(200, BOTH));
        assertNull(change(200, BOTH));
        assertEquals(INTERVAL, visit(300, BOTH));
    }

    @Test
    void theIntervalStartsAgainAfterAnyOtherReason() {
        config.breakoutMilliBps = 100;
        mid += MID / 1000;
        assertEquals(BREAKOUT, change(50, BOTH));
        assertNull(change(149, BOTH));
        assertEquals(INTERVAL, visit(150, BOTH));
    }

    @Test
    void withNoIntervalEveryChangeIsSent() {
        config.intervalMicros = 0;
        throttle.onConfigChanged(CELL);
        assertEquals(CONFIG, visit(1, BOTH));

        assertEquals(INTERVAL, change(1, BOTH));
        assertEquals(INTERVAL, change(1, BOTH));
        assertNull(visit(1, BOTH));
        assertFalse(throttle.isHolding(CELL));
    }

    @Test
    void aBandThatGoesIsWithdrawnAtOnceAndOneThatComesBackWaits() {
        assertEquals(WITHDRAWAL, change(10, SMALL));
        assertNull(change(20, BOTH));
        assertTrue(throttle.isHolding(CELL));
        // Gone again before it was ever shown: nothing to take back.
        assertNull(change(30, SMALL));
        assertNull(change(40, BOTH));
        assertEquals(INTERVAL, visit(110, BOTH));
        assertEquals(WITHDRAWAL, change(120, NONE));
    }

    @Test
    void oneBandForAnotherIsAWithdrawalToo() {
        assertEquals(WITHDRAWAL, change(10, SMALL));
        assertEquals(WITHDRAWAL, change(20, 0b10));
    }

    @Test
    void aBreakoutNeedsTheMoveAndTheFloor() {
        config.breakoutMilliBps = 100; // one part in 100,000, here 10,000
        config.breakoutFloorMicros = 20;
        throttle.onConfigChanged(CELL);
        assertEquals(CONFIG, visit(10, BOTH));

        mid = MID + 9_999;
        assertNull(change(50, BOTH));
        mid = MID + 10_000;
        assertNull(change(29, BOTH));
        // The floor does not fire by itself.
        assertEquals(nanos(110), throttle.nextVisit(CELL));
        assertEquals(BREAKOUT, change(30, BOTH));
        // It is measured from the last price sent, not from the first.
        mid = MID - 1;
        assertNull(change(40, BOTH));
        assertEquals(BREAKOUT, change(50, BOTH));
        assertNull(visit(90, BOTH));
    }

    @Test
    void knowsWhichBreakoutsAreOfAMoveSeenBefore() {
        config.intervalMicros = 10_000;
        config.breakoutMilliBps = 100;
        config.breakoutFloorMicros = 20;
        mid = MID + 20_000;
        assertNull(change(19, BOTH));
        assertEquals(BREAKOUT, throttle.decide(CELL, config, mid, BOTH, nanos(20)));
        assertTrue(throttle.hadSeenMove(CELL));
        assertEquals(BREAKOUT, visit(20, BOTH));

        // It came back before the floor, so the next move is a new one.
        mid += 20_000;
        assertNull(change(30, BOTH));
        mid -= 20_000;
        assertNull(change(35, BOTH));
        mid += 20_000;
        throttle.onQuoteChanged(CELL);
        assertEquals(BREAKOUT, throttle.decide(CELL, config, mid, BOTH, nanos(45)));
        assertFalse(throttle.hadSeenMove(CELL));

        throttle.onRefused(CELL, nanos(45));
        assertEquals(BREAKOUT, throttle.decide(CELL, config, mid, BOTH, nanos(1_045)));
        assertTrue(throttle.hadSeenMove(CELL));
    }

    @Test
    void aBreakoutIsFreeFromTheFloorIfTheMoveWasSeenBeforeAndElseFromNow() {
        config.intervalMicros = 10_000;
        config.breakoutMilliBps = 100;
        config.breakoutFloorMicros = 20;
        mid = MID + 20_000;
        assertNull(change(19, BOTH));
        // Nobody came back when the floor was over, so this one is 25 late.
        assertEquals(BREAKOUT, decide(45, BOTH));
        assertEquals(nanos(20), throttle.freeSince(CELL, config, BREAKOUT, nanos(45)));
        assertEquals(BREAKOUT, visit(45, BOTH));

        // The floor is long over, but nobody could have sent a move that had not happened.
        mid += 20_000;
        throttle.onQuoteChanged(CELL);
        assertEquals(BREAKOUT, decide(95, BOTH));
        assertEquals(nanos(95), throttle.freeSince(CELL, config, BREAKOUT, nanos(95)));
    }

    @Test
    void aRetryIsPendingOnlyWithinAMillisecondOfARefusal() {
        throttle.onQuoteChanged(CELL);
        assertNull(visit(50, BOTH));
        assertFalse(throttle.isRetryPending(CELL), "held by the interval, not by a refusal");
        assertEquals(INTERVAL, decide(100, BOTH));
        throttle.onRefused(CELL, nanos(100));

        assertNull(visit(1_099, BOTH));
        assertTrue(throttle.isRetryPending(CELL));
        assertEquals(INTERVAL, visit(1_100, BOTH));
        assertFalse(throttle.isRetryPending(CELL));
    }

    @Test
    void aSlowDriftAddsUpToABreakout() {
        config.breakoutMilliBps = 100;
        for (int i = 1; i < 10; i++) {
            mid += 1_000;
            assertNull(change(i, BOTH));
        }
        mid += 1_000;
        assertEquals(BREAKOUT, change(10, BOTH));
    }

    @Test
    void noBreakoutWhenItIsOffOrOneSideHasNoMid() {
        mid = 2 * MID;
        assertNull(change(10, BOTH));

        config.breakoutMilliBps = 1;
        mid = TierThrottle.NO_MID;
        assertEquals(WITHDRAWAL, change(20, NONE));
        mid = MID;
        assertNull(change(30, BOTH));
        assertTrue(throttle.isHolding(CELL));
    }

    @Test
    void theMidIsKeptAtAWithdrawalToo() {
        config.breakoutMilliBps = 100;
        mid = MID + 10_000;
        assertEquals(WITHDRAWAL, change(10, SMALL));
        assertNull(change(50, SMALL));
    }

    @Test
    void theMidIsKeptAtARefreshToo() {
        config.breakoutMilliBps = 100;
        mid = MID + 9_000;
        assertEquals(REFRESH, visit(SECOND, BOTH));
        mid = MID + 10_000;
        assertNull(change(SECOND + 50, BOTH));
    }

    @Test
    void theFirstRuleThatAppliesWins() {
        config.breakoutMilliBps = 1;
        mid = 2 * MID;
        throttle.onConfigChanged(CELL);
        throttle.onQuoteChanged(CELL);
        // Everything applies, then one less each time.
        assertEquals(CONFIG, decide(2 * SECOND, SMALL));
        throttle.onSent(CELL, config, CONFIG, MID, BOTH, nanos(0));
        throttle.onQuoteChanged(CELL);
        assertEquals(WITHDRAWAL, decide(2 * SECOND, SMALL));
        assertEquals(INTERVAL, decide(2 * SECOND, BOTH));
        assertEquals(BREAKOUT, decide(50, BOTH));
        mid = MID;
        assertNull(decide(50, BOTH));
    }

    @Test
    void aCellWithNothingToShowIsOnlyRefreshed() {
        config.breakoutMilliBps = 1;
        throttle.onConfigChanged(CELL);
        assertEquals(CONFIG, visit(10, NONE));

        mid = 2 * MID;
        assertNull(change(500, NONE));
        assertFalse(throttle.isHolding(CELL));
        assertEquals(nanos(SECOND + 10), throttle.nextVisit(CELL));
        assertEquals(REFRESH, visit(SECOND + 10, NONE));
        // A band to show makes it an ordinary change again.
        assertEquals(INTERVAL, change(SECOND + 200, SMALL));
    }

    @Test
    void aRefusedSendIsTriedAgainAfterAMillisecondAndChangesNothingElse() {
        throttle.onQuoteChanged(CELL);
        assertEquals(INTERVAL, decide(100, BOTH));
        throttle.onRefused(CELL, nanos(100));

        assertEquals(nanos(1_100), throttle.nextVisit(CELL));
        assertNull(change(1_099, NONE));
        assertFalse(throttle.isHolding(CELL));
        assertEquals(nanos(1_100), throttle.nextVisit(CELL));
        assertEquals(WITHDRAWAL, decide(1_100, NONE));
        assertEquals(INTERVAL, visit(1_100, BOTH));
        // Its beats were missed, so they start again.
        assertEquals(nanos(SECOND + 1_100), throttle.nextVisit(CELL));
        assertNull(change(1_199, BOTH));
        assertEquals(INTERVAL, visit(1_200, BOTH));
    }

    @Test
    void aRefusedConfigChangeIsStillAConfigChange() {
        throttle.onConfigChanged(CELL);
        assertEquals(CONFIG, decide(10, BOTH));
        throttle.onRefused(CELL, nanos(10));

        assertNull(visit(500, BOTH));
        assertEquals(CONFIG, visit(1_010, BOTH));
    }

    @Test
    void cellsDoNotTouchEachOther() {
        assertEquals(CONFIG, throttle.decide(CELL + 1, config, MID, BOTH, nanos(0)));
        throttle.onRefused(CELL + 1, nanos(0));

        assertEquals(INTERVAL, change(100, BOTH));
        assertNull(throttle.decide(CELL + 1, config, MID, BOTH, nanos(100)));
    }

    @Test
    void comparesABreakoutExactlyWhateverTheSizeOfThePrice() {
        // Twice a yen mid of 200, and the widest breakout there is, 1%.
        long yen = 40_000_000_000L;
        assertTrue(TierThrottle.hasBrokenOut(yen, yen + yen / 100, 100_000));
        assertTrue(TierThrottle.hasBrokenOut(yen, yen - yen / 100, 100_000));
        assertFalse(TierThrottle.hasBrokenOut(yen, yen + yen / 100 - 1, 100_000));
        // Half a basis point of 1e7 is 500, whatever way it rounds.
        assertFalse(TierThrottle.hasBrokenOut(10_000_001, 10_000_501, 500));
        assertTrue(TierThrottle.hasBrokenOut(10_000_001, 10_000_502, 500));
        // In 64 bits both sides of these would overflow.
        long wild = 5_000_000_000_000_000_000L;
        assertTrue(TierThrottle.hasBrokenOut(yen, wild, 50));
        assertTrue(TierThrottle.hasBrokenOut(wild, yen, 50));
        assertFalse(TierThrottle.hasBrokenOut(wild, wild + wild / 1_000_000, 50));
        assertTrue(TierThrottle.hasBrokenOut(wild, wild + wild / 100_000, 50));
    }

    private SendReason change(long micros, int bands) {
        throttle.onQuoteChanged(CELL);
        return visit(micros, bands);
    }

    /** Decides, and sends if told to. */
    private SendReason visit(long micros, int bands) {
        SendReason reason = decide(micros, bands);
        if (reason != null) {
            throttle.onSent(CELL, config, reason, mid, bands, nanos(micros));
        }
        return reason;
    }

    private SendReason decide(long micros, int bands) {
        return throttle.decide(CELL, config, mid, bands, nanos(micros));
    }

    private static long nanos(long micros) {
        return START + micros * 1_000;
    }
}
