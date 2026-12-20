package org.starquake.rfqload;

import org.starquake.refdata.CurrencyCode;
import org.starquake.refdata.PairRegistry;
import org.starquake.refdata.StandardBands;
import org.starquake.rfq.RfqRequest;
import org.starquake.rfq.Side;

import java.util.List;
import java.util.SplittableRandom;

/**
 * Who asks next, and for what. The first four clients are one of each tier (docs/RFQ.md, "Clients"), and ask often,
 * though within what they may. The rest take turns in a shuffled order, so each asks equally often and none goes over
 * its allowance, whatever its tier is.
 */
final class RequestMix {
    /**
     * What the first four clients may ask for in a second, from Platinum to Bronze. Every client has at least the last.
     */
    private static final int[] ALLOWED_PER_SECOND = {1_000, 500, 100, 50};
    static final int ACTIVE_CLIENTS = ALLOWED_PER_SECOND.length;
    /** How much of its allowance a client uses at most, as requests come at random and not evenly. */
    private static final double MAX_USE = 0.8;
    /** The active clients have at most this share of all requests. */
    private static final double MAX_ACTIVE_SHARE = 0.2;
    private static final double SHARE_OF_FOCUS = 0.9;

    /** How often each pair is asked for, in the order of the registry. */
    private static final List<Integer> PAIR_WEIGHTS = List.of(
            300, 100, 120, 60, 40, 50, 30,
            40, 40, 25, 15, 15, 10,
            30, 10, 10, 10, 5,
            20, 5, 10, 10,
            10, 5, 5, 10, 5, 10);
    private static final int BUSIEST_PAIR = 1;

    private final PairRegistry pairs = PairRegistry.DEFAULT;
    private final SplittableRandom random;
    private final int heavyClient;
    /** Pair ids, each as often as its weight. */
    private final int[] weightedPairs;

    private final int[] everyone;
    private final int[] ordinary;
    private int nextOfEveryone;
    private int nextOrdinary;

    private Phase.Focus focus;
    /** The chance that the next request is from this active client or one before it. */
    private final double[] activeUpTo = new double[ACTIVE_CLIENTS];

    /** @param heavyClient the one that nearly all requests come from with {@link Phase.Focus#ONE_CLIENT} */
    RequestMix(SplittableRandom random, int clients, int heavyClient) {
        if (clients <= ACTIVE_CLIENTS || heavyClient < 1 || heavyClient > clients) {
            throw new IllegalArgumentException("clients=" + clients + " heavyClient=" + heavyClient);
        }
        this.random = random;
        this.heavyClient = heavyClient;
        weightedPairs = new int[PAIR_WEIGHTS.stream().mapToInt(Integer::intValue).sum()];
        int filled = 0;
        for (int pairId = 1; pairId <= pairs.maxPairId(); pairId++) {
            for (int i = 0; i < PAIR_WEIGHTS.get(pairId - 1); i++) {
                weightedPairs[filled++] = pairId;
            }
        }
        everyone = shuffled(1, clients);
        ordinary = shuffled(ACTIVE_CLIENTS + 1, clients);
    }

    /** @throws IllegalArgumentException if ordinary clients would have to ask more often than they may */
    void start(Phase phase) {
        focus = phase.focus();
        double rate = phase.perSecond();
        double toShare = focus == Phase.Focus.ONE_CLIENT ? rate * (1 - SHARE_OF_FOCUS) : rate;
        double allowed = 0;
        for (int perSecond : ALLOWED_PER_SECOND) {
            allowed += perSecond * MAX_USE;
        }
        double active = Math.min(allowed, toShare * MAX_ACTIVE_SHARE);
        double upTo = 0;
        for (int i = 0; i < ACTIVE_CLIENTS; i++) {
            upTo += active / toShare * ALLOWED_PER_SECOND[i] * MAX_USE / allowed;
            activeUpTo[i] = upTo;
        }
        double each = (toShare - active) / ordinary.length;
        double limit = ALLOWED_PER_SECOND[ACTIVE_CLIENTS - 1] * MAX_USE;
        if (focus != Phase.Focus.EVERY_CLIENT && each > limit) {
            throw new IllegalArgumentException("%.0f requests a second are %.0f from each client, and no client may be asked "
                    .formatted(rate, each) + "for more than " + (int) limit + ". Use more clients");
        }
    }

    /** Fills in everything but the request id. */
    void next(RfqRequest into) {
        into.clientId = nextClient();
        into.pairId = RfqRequest.ANY_PAIR;
        into.baseCurrency = CurrencyCode.NONE;
        into.maxResults = 1 + random.nextInt(5);
        int pairId = focus == Phase.Focus.ONE_PAIR && random.nextDouble() < SHARE_OF_FOCUS ? BUSIEST_PAIR
                : weightedPairs[random.nextInt(weightedPairs.length)];
        int kind = random.nextInt(100);
        if (kind < 90 || pairId == BUSIEST_PAIR && focus == Phase.Focus.ONE_PAIR) {
            into.pairId = pairId;
        } else if (kind < 97) {
            into.baseCurrency = pairs.baseCurrency(pairId);
        }
        into.side = 1 + random.nextInt(Side.values().length);
        into.amount = nextAmount();
        // Wide enough for most, so that now and then nothing passes.
        into.maxSpreadMilliBps = random.nextInt(10) == 0 ? 1_000 + random.nextInt(10_000) : 0;
        into.maxQuoteAgeMillis = random.nextInt(10) == 0 ? 1_000 : 0;
    }

    private int nextClient() {
        if (focus == Phase.Focus.EVERY_CLIENT) {
            int client = everyone[nextOfEveryone];
            nextOfEveryone = (nextOfEveryone + 1) % everyone.length;
            return client;
        }
        if (focus == Phase.Focus.ONE_CLIENT && random.nextDouble() < SHARE_OF_FOCUS) {
            return heavyClient;
        }
        double pick = random.nextDouble();
        for (int i = 0; i < ACTIVE_CLIENTS; i++) {
            if (pick < activeUpTo[i]) {
                return i + 1;
            }
        }
        int client = ordinary[nextOrdinary];
        nextOrdinary = (nextOrdinary + 1) % ordinary.length;
        return client;
    }

    private long nextAmount() {
        int pick = random.nextInt(100);
        long band = StandardBands.volume(pick < 60 ? 0 : pick < 85 ? 1 : pick < 95 ? 2 : 3);
        return random.nextBoolean() ? band : band - 1_000L * random.nextInt(500);
    }

    private int[] shuffled(int first, int last) {
        int[] ids = new int[last - first + 1];
        for (int i = 0; i < ids.length; i++) {
            int other = random.nextInt(i + 1);
            ids[i] = ids[other];
            ids[other] = first + i;
        }
        return ids;
    }
}
