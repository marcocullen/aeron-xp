package org.starquake.rfqload;

import org.junit.jupiter.api.Test;
import org.starquake.refdata.PairRegistry;
import org.starquake.rfq.RfqReason;
import org.starquake.rfq.RfqRequest;

import java.util.Arrays;
import java.util.SplittableRandom;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RequestMixTest {
    private static final long SECOND = 1_000_000_000L;
    private static final int[] ALLOWED = {1_000, 500, 100, 50};

    private final RequestMix mix = new RequestMix(new SplittableRandom(1), 5_000, 1);
    private final RfqRequest request = new RfqRequest();

    @Test
    void aFewAskOftenAndNobodyGoesOverItsAllowance() {
        // The highest rate that 5,000 clients may be asked for, and the target.
        for (int rate : new int[]{10_000, 200_000}) {
            Phase phase = new Phase("", Phase.Focus.NORMAL, rate * 5L, 5 * SECOND, 0);
            mix.start(phase);
            Timetable timetable = new Timetable(new SplittableRandom(2));
            timetable.start(0, phase.requests(), phase.durationNanos());
            // As in the service: full at the start, and filled up evenly over a second.
            double[] left = new double[5_001];
            long[] at = new long[5_001];
            int[] count = new int[5_001];
            for (int id = 1; id <= 5_000; id++) {
                left[id] = allowed(id);
            }
            for (; timetable.hasNext(); timetable.take()) {
                mix.next(request);
                int id = request.clientId;
                long now = timetable.nextDue();
                left[id] = Math.min(allowed(id), left[id] + (now - at[id]) / 1e9 * allowed(id)) - 1;
                at[id] = now;
                count[id]++;
                assertTrue(left[id] >= 0, "client " + id + " at " + rate);
            }
            assertEquals(4_000, count[1], 250, "Platinum");
            assertEquals(2_000, count[2], 200, "Gold");
            int[] ordinary = Arrays.copyOfRange(count, 5, 5_001);
            assertTrue(Arrays.stream(ordinary).max().orElseThrow() - Arrays.stream(ordinary).min().orElseThrow() <= 1);
        }
    }

    private static int allowed(int clientId) {
        return ALLOWED[Math.min(clientId, 4) - 1];
    }

    @Test
    void aRateThatWouldTakeClientsOverTheirAllowanceIsRefused() {
        assertThrows(IllegalArgumentException.class,
                () -> mix.start(new Phase("", Phase.Focus.NORMAL, 250_000, SECOND, 0)));
        // Refusals are the point of this one.
        mix.start(new Phase("", Phase.Focus.ONE_CLIENT, 250_000, SECOND, 0));
    }

    @Test
    void inABurstEveryClientAsksTwice() {
        mix.start(new Phase("", Phase.Focus.EVERY_CLIENT, 10_000, SECOND, 0));
        int[] count = new int[5_001];
        for (int i = 0; i < 10_000; i++) {
            mix.next(request);
            count[request.clientId]++;
        }
        assertTrue(Arrays.stream(count).skip(1).allMatch(times -> times == 2));
    }

    @Test
    void requestsAreValidAndMostAreForBusyPairs() {
        mix.start(new Phase("", Phase.Focus.NORMAL, 10_000, SECOND, 0));
        int[] byPair = new int[PairRegistry.DEFAULT.maxPairId() + 1];
        for (int i = 0; i < 100_000; i++) {
            mix.next(request);
            assertEquals(RfqReason.NONE, request.check(PairRegistry.DEFAULT));
            byPair[request.pairId]++;
        }
        assertEquals(10_000, byPair[RfqRequest.ANY_PAIR], 1_000, "leave the pair open");
        assertEquals(byPair[1], Arrays.stream(byPair).max().orElseThrow());
        assertTrue(Arrays.stream(byPair).allMatch(count -> count > 100), Arrays.toString(byPair));
    }

    @Test
    void nearlyAllForOnePairOrFromOneClient() {
        mix.start(new Phase("", Phase.Focus.ONE_PAIR, 10_000, SECOND, 0));
        int onePair = 0;
        for (int i = 0; i < 10_000; i++) {
            mix.next(request);
            onePair += request.pairId == 1 ? 1 : 0;
        }
        assertTrue(onePair > 9_000, "for EURUSD: " + onePair);

        mix.start(new Phase("", Phase.Focus.ONE_CLIENT, 10_000, SECOND, 0));
        int oneClient = 0;
        for (int i = 0; i < 10_000; i++) {
            mix.next(request);
            oneClient += request.clientId == 1 ? 1 : 0;
        }
        assertEquals(9_100, oneClient, 200);
    }
}
