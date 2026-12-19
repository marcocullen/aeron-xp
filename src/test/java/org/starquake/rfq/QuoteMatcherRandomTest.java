package org.starquake.rfq;

import org.junit.jupiter.api.Test;
import org.starquake.codec.ClientQuote;
import org.starquake.config.ClientRecord;
import org.starquake.config.Overlay;
import org.starquake.config.OverlayProblem;
import org.starquake.refdata.PairRegistry;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.TreeMap;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The real matcher against {@link SlowMatcher}, on random markets, clients and requests. */
class QuoteMatcherRandomTest {
    private static final PairRegistry PAIRS = PairRegistry.DEFAULT;
    private static final int MARKETS = 500;
    private static final int REQUESTS_PER_MARKET = 40;
    private static final long[] AMOUNTS = {1, 1_000_000, 5_000_000, 10_000_000, 25_000_000, 100_000_000};
    private static final int[] PUBLISHERS = {0, -5, 9};

    private final Map<String, Integer> seen = new TreeMap<>();

    @Test
    void agreesWithTheSlowOne() {
        for (int seed = 0; seed < MARKETS; seed++) {
            oneMarket(seed, new Random(seed));
        }
        // Otherwise the test would prove less than it seems to.
        for (String needed : List.of("QUOTED NONE", "NO_PRICE NONE", "NO_MATCH AMOUNT", "NO_MATCH CLIENT",
                "NO_MATCH AGE", "NO_MATCH SPREAD", "size tie", "pair tie", "full answer", "refused quote")) {
            assertTrue(seen.getOrDefault(needed, 0) >= 100, needed + " is too rare: " + seen);
        }
    }

    private void oneMarket(int seed, Random random) {
        QuoteMatcher real = new QuoteMatcher(PAIRS);
        SlowMatcher slow = new SlowMatcher(PAIRS);
        // The real one's clock starts anywhere, also just before it overflows. The slow one's starts at 0.
        long clockStart = switch (random.nextInt(4)) {
            case 0 -> Long.MAX_VALUE - random.nextInt(2_000_000_000);
            case 1 -> -random.nextInt(2_000_000_000);
            default -> random.nextLong();
        };
        int activePairs = 1 + random.nextInt(PAIRS.maxPairId());
        long now = 0;
        long sequence = 0;
        for (int request = 0; request < REQUESTS_PER_MARKET; request++) {
            for (int i = random.nextInt(60); i > 0; i--) {
                now += random.nextInt(8_000_000);
                int tierId = pick(random, 40) ? random.nextInt(7) - 1 : 1 + random.nextInt(2);
                int publisher = PUBLISHERS[random.nextInt(PUBLISHERS.length)];
                if (pick(random, 60)) {
                    real.onPublisherLost(tierId, publisher);
                    slow.onPublisherLost(tierId, publisher);
                }
                ClientQuote quote = randomQuote(random, tierId, activePairs, ++sequence);
                boolean kept = slow.onQuote(tierId, publisher, quote, now);
                assertEquals(kept, real.onQuote(tierId, publisher, quote, clockStart + now));
                count(kept ? "kept quote" : "refused quote");
            }
            now += pick(random, 30) ? 2_400_000_000L : random.nextInt(50_000_000);
            compare(seed + "/" + request, real, slow, randomRequest(random, activePairs), randomClient(random), now,
                    clockStart);
        }
    }

    private void compare(String which, QuoteMatcher real, SlowMatcher slow, RfqRequest request, ClientRecord client,
                         long now, long clockStart) {
        assertEquals(RfqReason.NONE, request.check(PAIRS));
        assertEquals(OverlayProblem.NONE, client.check());
        SlowMatcher.Result expected = slow.answer(request, client, now);
        RfqAnswer answer = new RfqAnswer();
        real.answer(request, client, clockStart + now, answer);

        assertEquals(expected.status(), RfqStatus.of(answer.status), which);
        assertEquals(expected.reason(), RfqReason.of(answer.reason), which);
        List<SlowMatcher.Match> matches = new ArrayList<>();
        for (int i = 0; i < answer.matchCount; i++) {
            assertTrue(0 < answer.bids[i] && answer.bids[i] < answer.asks[i], which);
            matches.add(new SlowMatcher.Match(answer.pairIds[i], answer.volumes[i], answer.bids[i], answer.asks[i],
                    answer.quoteSequences[i]));
        }
        assertEquals(expected.matches(), matches, which);

        count(expected.status() + " " + expected.reason());
        if (expected.sizeTies() > 0) {
            count("size tie");
        }
        if (expected.pairTies() > 0) {
            count("pair tie");
        }
        if (matches.size() == request.maxResults) {
            count("full answer");
        }
    }

    private static ClientQuote randomQuote(Random random, int tierId, int activePairs, long sequence) {
        ClientQuote quote = new ClientQuote();
        quote.sequence = sequence;
        quote.tierId = pick(random, 100) ? random.nextInt(6) : tierId;
        quote.pairId = pick(random, 100) ? random.nextInt(40) - 5 : 1 + random.nextInt(activePairs);
        quote.bandCount = pick(random, 10) ? random.nextInt(ClientQuote.MAX_BANDS + 1) : random.nextInt(5);
        boolean known = quote.pairId >= 1 && quote.pairId <= PAIRS.maxPairId();
        long tick = known ? PAIRS.tickUnits(quote.pairId) : 1;
        // Few different prices, each twice the one before, so that the same cost is common. Some are close to 0.
        long mid = pick(random, 10) ? 150 : 50_000L << random.nextInt(3);
        for (int band = 0; band < quote.bandCount; band++) {
            long half = (mid / 50_000 + 1) * (1 + random.nextInt(3));
            quote.volumes[band] = AMOUNTS[1 + random.nextInt(AMOUNTS.length - 1)];
            quote.bids[band] = (mid - half) * tick;
            quote.asks[band] = (mid + half) * tick;
            if (pick(random, 15)) {
                spoil(random, quote, band, tick);
            }
        }
        return quote;
    }

    /** Off the tick, huge, equal, crossed, or not positive. */
    private static void spoil(Random random, ClientQuote quote, int band, long tick) {
        switch (random.nextInt(7)) {
            case 0 -> quote.bids[band] -= random.nextInt((int) tick + 1);
            case 1 -> quote.asks[band] = LastQuotes.MAX_PRICE - random.nextInt(3) + 1;
            case 2 -> quote.bids[band] = quote.asks[band];
            case 3 -> quote.bids[band] = quote.asks[band] + tick;
            case 4 -> quote.bids[band] = -random.nextInt(3);
            case 5 -> quote.volumes[band] = -random.nextInt(2);
            default -> {
                quote.asks[band] = LastQuotes.MAX_PRICE - random.nextInt(1_000);
                quote.bids[band] = quote.asks[band] - 1 - random.nextInt(100_000_000);
            }
        }
    }

    private static ClientRecord randomClient(Random random) {
        ClientRecord client = Boards.client(1 + random.nextInt(2));
        // Plain ones too: an overlay makes the same cost for two pairs rare.
        if (random.nextBoolean()) {
            randomise(random, client.general);
        }
        for (int i = random.nextInt(8); i > 0; i--) {
            randomise(random, client.own(1 + random.nextInt(PAIRS.maxPairId())));
        }
        return client;
    }

    private static void randomise(Random random, Overlay overlay) {
        overlay.enabled = !pick(random, 5);
        overlay.markupTicks = pick(random, 4) ? random.nextInt(251) - 50 : random.nextInt(10) - 5;
        overlay.skewTicks = pick(random, 4) ? random.nextInt(201) - 100 : random.nextInt(5) - 2;
        overlay.minSpreadTicks = pick(random, 10) ? 1 + random.nextInt(5_000) : 1 + random.nextInt(8);
        overlay.maxAmount = AMOUNTS[random.nextInt(AMOUNTS.length)];
    }

    private static RfqRequest randomRequest(Random random, int activePairs) {
        int pairId = random.nextBoolean() ? RfqRequest.ANY_PAIR : 1 + random.nextInt(activePairs);
        RfqRequest request = Boards.request(pairId, AMOUNTS[random.nextInt(AMOUNTS.length)] + random.nextInt(2));
        if (pairId == RfqRequest.ANY_PAIR && random.nextBoolean()) {
            request.baseCurrency = PAIRS.baseCurrency(1 + random.nextInt(activePairs));
        }
        request.side = 1 + random.nextInt(3);
        // 4 ticks on 50,000 are 800, so some of these are met exactly.
        request.maxSpreadMilliBps = random.nextBoolean() ? 0 : 200 * (1 + random.nextInt(12));
        request.maxQuoteAgeMillis = random.nextBoolean() ? 0 : 1 + random.nextInt(400);
        request.maxResults = 1 + random.nextInt(RfqRequest.MAX_RESULTS);
        return request;
    }

    private static boolean pick(Random random, int oneIn) {
        return random.nextInt(oneIn) == 0;
    }

    private void count(String what) {
        seen.merge(what, 1, Integer::sum);
    }
}
