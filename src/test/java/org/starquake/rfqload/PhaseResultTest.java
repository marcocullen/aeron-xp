package org.starquake.rfqload;

import org.junit.jupiter.api.Test;
import org.starquake.rfq.RfqStatus;

import java.util.SplittableRandom;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PhaseResultTest {
    private final PhaseResult result = new PhaseResult(new Phase("test", Phase.Focus.NORMAL, 10, 1_000_000_000, 0),
            new SplittableRandom(1));

    PhaseResultTest() {
        result.due = 10;
        result.sent = 10;
        result.answers[RfqStatus.QUOTED.id] = 10;
    }

    @Test
    void withoutCheckingItSaysSo() {
        assertTrue(result.isRight());
        assertTrue(result.summary().contains("prices not checked"), result.summary());
    }

    @Test
    void oneThatCouldCheckNothingIsNotRight() {
        result.checks.wanted = true;
        result.checks.unknownQuote = 3;
        result.checks.unknownRecord = 2;
        result.checks.skipped = 1;
        assertFalse(result.isRight());
        assertTrue(result.summary().contains("0 right, 0 wrong, 0 outdated, not checked: 3 quote not heard, 0 several "
                + "engines, 2 record not heard, 1 skipped"), result.summary());
        result.checks.right = 1;
        assertTrue(result.isRight());
        result.checks.wrong = 1;
        assertFalse(result.isRight());
    }

    @Test
    void whatGaveWay() {
        assertEquals(PhaseResult.GaveWay.NOTHING, result.gaveWay());
        result.disconnected = 1;
        assertEquals(PhaseResult.GaveWay.SERVICE, result.gaveWay());
        result.driverThreadWorking = 0.9;
        assertEquals(PhaseResult.GaveWay.SIMULATOR, result.gaveWay());
    }
}
