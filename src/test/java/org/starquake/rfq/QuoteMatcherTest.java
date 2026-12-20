package org.starquake.rfq;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.starquake.Allocations;
import org.starquake.codec.ClientQuote;
import org.starquake.config.ClientRecord;
import org.starquake.config.Overlay;
import org.starquake.refdata.ClientTier;
import org.starquake.refdata.CurrencyCode;
import org.starquake.refdata.PairRegistry;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.starquake.rfq.Boards.EURUSD;
import static org.starquake.rfq.Boards.GOLD;
import static org.starquake.rfq.Boards.USDJPY;
import static org.starquake.rfq.Boards.pairId;
import static org.starquake.rfq.Boards.quote;
import static org.starquake.rfq.Boards.request;
import static org.starquake.rfq.Boards.set;

class QuoteMatcherTest {
    private static final long MILLION = 1_000_000;
    private static final long MILLIS = 1_000_000;
    /** A monotonic clock may well be negative. */
    private static final long NOW = -5_000_000_000_000L;
    private static final int ENGINE = -77;
    /** Of a pair that is not against the yen, and of one that is. */
    private static final long TICK = 1_000;
    private static final long YEN_TICK = 100_000;
    private static final long PRICE = 108_000_000;

    private final QuoteMatcher board = new QuoteMatcher(PairRegistry.DEFAULT);
    private final RfqAnswer answer = new RfqAnswer();
    private ClientRecord client;

    @BeforeEach
    void aClientWithoutAnOverlay() {
        client = Boards.client(GOLD);
    }

    // What is found.

    @Test
    void forOnePairTheSmallestBandThatIsLargeEnoughComesFirst() {
        give(quote(GOLD, EURUSD, MILLION, PRICE, PRICE + 2 * TICK, 5 * MILLION, PRICE - TICK, PRICE + 3 * TICK,
                10 * MILLION, PRICE - 2 * TICK, PRICE + 4 * TICK));
        ask(request(EURUSD, 2 * MILLION));
        assertMatches("EURUSD 5000000", "EURUSD 10000000");
        assertEquals(PRICE - TICK, answer.bids[0]);
        assertEquals(PRICE + 3 * TICK, answer.asks[0]);
    }

    @Test
    void aBandOfExactlyTheAmountIsEnoughAndSizesAreNeverAddedUp() {
        give(quote(GOLD, EURUSD, 25 * MILLION, PRICE, PRICE + TICK, 10 * MILLION, PRICE, PRICE + TICK));
        ask(request(EURUSD, 25 * MILLION));
        assertMatches("EURUSD 25000000");
        ask(request(EURUSD, 25 * MILLION + 1));
        assertNoMatch(RfqReason.AMOUNT);
    }

    @Test
    void onlyThePairOrTheBaseCurrencyAskedFor() {
        for (String symbol : List.of("EURUSD", "GBPUSD", "EURCHF", "USDCHF")) {
            give(tight(pairId(symbol)));
        }
        ask(request(pairId("GBPUSD"), MILLION));
        assertMatches("GBPUSD 1000000");
        RfqRequest euros = request(RfqRequest.ANY_PAIR, MILLION);
        euros.baseCurrency = CurrencyCode.of("EUR");
        ask(euros);
        assertMatches("EURUSD 1000000", "EURCHF 1000000");
        ask(request(RfqRequest.ANY_PAIR, MILLION));
        assertEquals(4, answer.matchCount);
    }

    @Test
    void onlyThePricesOfTheClientsOwnTier() {
        for (ClientTier tier : ClientTier.values()) {
            board.onQuote(tier.id, ENGINE, quote(tier.id, EURUSD, MILLION, PRICE + tier.id * TICK, PRICE + 9 * TICK),
                    NOW);
        }
        for (int tierId = ClientTier.PLATINUM.id; tierId <= ClientTier.BRONZE.id; tierId++) {
            client.tierId = tierId;
            ask(request(RfqRequest.ANY_PAIR, MILLION));
            assertEquals(1, answer.matchCount);
            assertEquals(PRICE + tierId * TICK, answer.bids[0]);
        }
    }

    @Test
    void aMatchCarriesTheTimesAndNumbersOfItsQuote() {
        ClientQuote quote = tight(EURUSD);
        quote.sequence = 1;
        quote.configRevision = 2;
        quote.newestSourceTimeNanos = 3;
        quote.newestReceiveTimeNanos = 4;
        quote.sendTimeNanos = 5;
        quote.heldNanos = 6;
        board.onQuote(GOLD, ENGINE, quote, NOW - 7);
        board.onQuote(GOLD, ENGINE, quote(GOLD, USDJPY, MILLION, PRICE, 2 * PRICE), NOW);
        quote.sequence = 99; // Copied, so this must not show.
        ask(request(RfqRequest.ANY_PAIR, MILLION));
        assertMatches("EURUSD 1000000", "USDJPY 1000000");
        assertEquals(List.of(1L, 2L, 3L, 4L, 5L, 6L, NOW - 7), List.of(answer.quoteSequences[0],
                answer.configRevisions[0], answer.newestSourceTimeNanos[0], answer.newestReceiveTimeNanos[0],
                answer.quoteSendTimeNanos[0], answer.heldNanos[0], answer.storeTimeNanos[0]));
        assertEquals(NOW, answer.storeTimeNanos[1]);
    }

    @Test
    void anAnswerHasNothingLeftOfTheOneBefore() {
        give(tight(EURUSD));
        ask(request(EURUSD, 2 * MILLION));
        assertNoMatch(RfqReason.AMOUNT);
        ask(request(EURUSD, MILLION));
        assertMatches("EURUSD 1000000");
        ask(request(USDJPY, MILLION));
        assertNoPrice();
    }

    // Ranking.

    @Test
    void theLowestCostInBasisPointsComesFirstNotTheFewestTicks() {
        // 2 ticks on 0.5 are 0.4 bps, 3 ticks on 2.0 are 0.15.
        give(quote(GOLD, pairId("AUDUSD"), MILLION, 50_000_000, 50_000_000 + 2 * TICK));
        give(quote(GOLD, pairId("GBPNZD"), MILLION, 200_000_000, 200_000_000 + 3 * TICK));
        // A yen tick is 0.001. One on 150 is 0.07 bps.
        give(quote(GOLD, USDJPY, MILLION, 15_000_000_000L, 15_000_000_000L + YEN_TICK));
        ask(request(RfqRequest.ANY_PAIR, MILLION));
        assertMatches("USDJPY 1000000", "GBPNZD 1000000", "AUDUSD 1000000");
    }

    @Test
    void atTheSameCostTheSmallerBandThenTheLowerPair() {
        give(quote(GOLD, pairId("GBPUSD"), 5 * MILLION, PRICE, PRICE + TICK, MILLION, PRICE, PRICE + TICK));
        // Twice the price and twice the spread is the same cost.
        give(quote(GOLD, pairId("EURAUD"), MILLION, 2 * PRICE, 2 * PRICE + 2 * TICK));
        give(quote(GOLD, EURUSD, 3 * MILLION, PRICE, PRICE + TICK, 5 * MILLION, PRICE, PRICE + TICK));
        ask(request(RfqRequest.ANY_PAIR, MILLION));
        assertMatches("GBPUSD 1000000", "EURAUD 1000000", "EURUSD 3000000", "EURUSD 5000000", "GBPUSD 5000000");
    }

    @Test
    void aDifferenceInTheLastUnitOfAHugePriceDecides() {
        long huge = LastQuotes.MAX_PRICE;
        give(quote(GOLD, EURUSD, MILLION, huge / 2, huge));
        give(quote(GOLD, USDJPY, MILLION, huge / 2 + 1, huge));
        ask(request(RfqRequest.ANY_PAIR, MILLION));
        assertMatches("USDJPY 1000000", "EURUSD 1000000");
    }

    @Test
    void theBestTenWhateverTheOrderTheyCameInAndFewerIfAsked() {
        List<Integer> pairIds = new ArrayList<>();
        for (int pairId = 1; pairId <= PairRegistry.DEFAULT.maxPairId(); pairId++) {
            pairIds.add(pairId);
        }
        Collections.reverse(pairIds);
        for (int pairId : pairIds) {
            // The higher the id, the tighter.
            give(quote(GOLD, pairId, MILLION, 100 * PRICE, 100 * PRICE + (30 - pairId) * YEN_TICK));
        }
        ask(request(RfqRequest.ANY_PAIR, MILLION));
        assertEquals(10, answer.matchCount);
        for (int i = 0; i < 10; i++) {
            assertEquals(28 - i, answer.pairIds[i]);
        }
        RfqRequest one = request(RfqRequest.ANY_PAIR, MILLION);
        one.maxResults = 1;
        ask(one);
        assertEquals(1, answer.matchCount);
        assertEquals(28, answer.pairIds[0]);
    }

    // Filters.

    @Test
    void theClientsLimitIsForTheAmountAskedNotTheBand() {
        client.general.maxAmount = 2 * MILLION;
        give(quote(GOLD, EURUSD, 25 * MILLION, PRICE, PRICE + TICK));
        ask(request(EURUSD, 2 * MILLION));
        assertMatches("EURUSD 25000000");
        ask(request(EURUSD, 2 * MILLION + 1));
        assertNoMatch(RfqReason.CLIENT);
    }

    @Test
    void anAgeOfExactlyTheLimitPasses() {
        give(tight(EURUSD));
        RfqRequest request = request(EURUSD, MILLION);
        request.maxQuoteAgeMillis = 100;
        board.answer(request, client, NOW + 100 * MILLIS, answer);
        assertMatches("EURUSD 1000000");
        board.answer(request, client, NOW + 100 * MILLIS + 1, answer);
        assertNoMatch(RfqReason.AGE);
    }

    @Test
    void aPriceNotHeardForTwoAndAHalfSecondsIsNoPriceWhateverTheRequestAccepts() {
        give(tight(EURUSD));
        RfqRequest request = request(EURUSD, MILLION);
        for (int accepted : new int[] {0, Integer.MAX_VALUE}) {
            request.maxQuoteAgeMillis = accepted;
            board.answer(request, client, NOW + 2_500 * MILLIS - 1, answer);
            assertMatches("EURUSD 1000000");
            board.answer(request, client, NOW + 2_500 * MILLIS, answer);
            assertNoPrice();
        }
    }

    @Test
    void agesHoldWhenTheClockPassesItsEnd() {
        board.onQuote(GOLD, ENGINE, tight(EURUSD), Long.MAX_VALUE - 10);
        RfqRequest request = request(EURUSD, MILLION);
        request.maxQuoteAgeMillis = 1;
        board.answer(request, client, Long.MIN_VALUE + 10, answer);
        assertMatches("EURUSD 1000000");
        board.answer(request, client, Long.MIN_VALUE + 2_500 * MILLIS, answer);
        assertNoPrice();
    }

    @Test
    void aSpreadOfExactlyTheLimitPasses() {
        // 2 on a mid of 100,000 is 0.2 bps, so 200 thousandths.
        give(quote(GOLD, EURUSD, MILLION, 99_999_000, 100_001_000));
        RfqRequest request = request(EURUSD, MILLION);
        request.maxSpreadMilliBps = 200;
        ask(request);
        assertMatches("EURUSD 1000000");
        request.maxSpreadMilliBps = 199;
        ask(request);
        assertNoMatch(RfqReason.SPREAD);
        // It is the client's own price that counts.
        request.maxSpreadMilliBps = 200;
        client.general.markupTicks = 1;
        ask(request);
        assertNoMatch(RfqReason.SPREAD);
    }

    @Test
    void aWideSpreadOnAHugePriceDoesNotOverflow() {
        give(quote(GOLD, EURUSD, MILLION, 1, LastQuotes.MAX_PRICE));
        RfqRequest request = request(EURUSD, MILLION);
        request.maxSpreadMilliBps = 19_999_999; // Just under twice the mid, which is as wide as it gets.
        ask(request);
        assertNoMatch(RfqReason.SPREAD);
        request.maxSpreadMilliBps = Integer.MAX_VALUE;
        ask(request);
        assertMatches("EURUSD 1000000");
    }

    @Test
    void theReasonIsTheFirstFilterThatLeftNothingOverAllCandidates() {
        // EURUSD: large enough but too old. GBPUSD: new, but too small. USDJPY: over the client's limit for the pair.
        set(client.own(USDJPY), 0, 0, 1, MILLION);
        board.onQuote(GOLD, ENGINE, quote(GOLD, EURUSD, 5 * MILLION, PRICE, PRICE + TICK), NOW - 200 * MILLIS);
        give(tight(pairId("GBPUSD")));
        give(quote(GOLD, USDJPY, 5 * MILLION, PRICE, PRICE + YEN_TICK));
        RfqRequest request = request(RfqRequest.ANY_PAIR, 2 * MILLION);
        request.maxQuoteAgeMillis = 100;
        ask(request);
        assertNoMatch(RfqReason.AGE);
        // One that only the spread stops, on a pair with a lower id than the others' would have been.
        give(quote(GOLD, pairId("AUDUSD"), 5 * MILLION, PRICE, 2 * PRICE));
        request.maxSpreadMilliBps = 1_000;
        ask(request);
        assertNoMatch(RfqReason.SPREAD);
        board.onQuote(GOLD, ENGINE, quote(GOLD, EURUSD), NOW);
        board.onQuote(GOLD, ENGINE, quote(GOLD, pairId("AUDUSD")), NOW);
        ask(request);
        assertNoMatch(RfqReason.CLIENT);
        board.onQuote(GOLD, ENGINE, quote(GOLD, USDJPY), NOW);
        ask(request);
        assertNoMatch(RfqReason.AMOUNT);
    }

    // The overlay.

    @Test
    void markupAndSkewInTicksOfThePair() {
        set(client.general, 3, -1, 1, 1_000 * MILLION);
        give(quote(GOLD, EURUSD, MILLION, PRICE, PRICE + TICK));
        ask(request(EURUSD, MILLION));
        assertPrice(PRICE - 4 * TICK, PRICE + 3 * TICK);

        long yen = 15_012_300_000L;
        give(quote(GOLD, USDJPY, MILLION, yen, yen + YEN_TICK));
        ask(request(USDJPY, MILLION));
        assertPrice(yen - 4 * YEN_TICK, yen + 3 * YEN_TICK);
    }

    @Test
    void aTighterPriceIsWidenedEvenlyAwayFromTheMiddle() {
        give(quote(GOLD, EURUSD, MILLION, PRICE, PRICE + 2 * TICK));
        client.general.minSpreadTicks = 2;
        ask(request(EURUSD, MILLION));
        assertPrice(PRICE, PRICE + 2 * TICK);
        client.general.minSpreadTicks = 4;
        ask(request(EURUSD, MILLION));
        assertPrice(PRICE - TICK, PRICE + 3 * TICK);
        // Half a tick on each side does not exist, so a whole one.
        client.general.minSpreadTicks = 3;
        ask(request(EURUSD, MILLION));
        assertPrice(PRICE - TICK, PRICE + 3 * TICK);
    }

    @Test
    void aDiscountThatCrossesThePriceLeavesTheMinimumSpreadAroundTheMiddle() {
        give(quote(GOLD, EURUSD, MILLION, PRICE, PRICE + 10 * TICK));
        for (int discount : new int[] {5, 6, 50}) { // Equal, crossed, far crossed.
            client.general.markupTicks = -discount;
            client.general.minSpreadTicks = 2;
            ask(request(EURUSD, MILLION));
            assertPrice(PRICE + 4 * TICK, PRICE + 6 * TICK);
            client.general.minSpreadTicks = 1;
            ask(request(EURUSD, MILLION));
            assertPrice(PRICE + 4 * TICK, PRICE + 6 * TICK);
        }
    }

    @Test
    void aBidThatIsNotPositiveIsNoPrice() {
        give(quote(GOLD, EURUSD, MILLION, 10 * TICK, 12 * TICK));
        client.general.markupTicks = 9;
        ask(request(EURUSD, MILLION));
        assertPrice(TICK, 21 * TICK);
        client.general.markupTicks = 10;
        ask(request(EURUSD, MILLION));
        assertNoPrice();
        client.general.markupTicks = 200;
        ask(request(EURUSD, MILLION));
        assertNoPrice();
        // The widening takes it below zero, where plain division would round towards the middle.
        client.general.markupTicks = 0;
        client.general.minSpreadTicks = 5_000;
        ask(request(EURUSD, MILLION));
        assertNoPrice();
        assertEquals(-3 * TICK, ClientPrice.bid(10 * TICK, 11 * TICK, widened(26), TICK), "-2.5 ticks");
        assertEquals(24 * TICK, ClientPrice.ask(10 * TICK, 11 * TICK, widened(26), TICK));
    }

    @Test
    void aPairsOwnSettingReplacesTheGeneralOneCompletely() {
        set(client.general, 5, 7, 40, MILLION);
        Overlay own = client.own(EURUSD);
        set(own, 1, 0, 1, 10 * MILLION);
        give(quote(GOLD, EURUSD, 10 * MILLION, PRICE, PRICE + TICK));
        ask(request(EURUSD, 10 * MILLION));
        assertPrice(PRICE - TICK, PRICE + 2 * TICK);
        client.removeOwn(EURUSD);
        ask(request(EURUSD, 10 * MILLION));
        assertNoMatch(RfqReason.CLIENT);
    }

    @Test
    void switchedOffForAllPairsOrForOne() {
        give(tight(EURUSD));
        give(tight(USDJPY));
        set(client.own(EURUSD), 0, 0, 1, MILLION);
        client.general.enabled = false;
        ask(request(RfqRequest.ANY_PAIR, MILLION));
        assertMatches("EURUSD 1000000");
        ask(request(USDJPY, MILLION));
        assertNoPrice();
        client.general.enabled = true;
        client.own(EURUSD).enabled = false;
        ask(request(RfqRequest.ANY_PAIR, MILLION));
        assertMatches("USDJPY 1000000");
        ask(request(EURUSD, MILLION));
        assertNoPrice();
    }

    // What is kept.

    @Test
    void aQuoteReplacesTheOneBeforeItWithAllItsBands() {
        give(quote(GOLD, EURUSD, MILLION, PRICE, PRICE + TICK, 5 * MILLION, PRICE, PRICE + TICK));
        give(quote(GOLD, EURUSD, 2 * MILLION, PRICE, PRICE + TICK));
        ask(request(EURUSD, 1));
        assertMatches("EURUSD 2000000");
        give(quote(GOLD, EURUSD));
        ask(request(EURUSD, 1));
        assertNoPrice();
    }

    @Test
    void whatIsForNoCellOfOursIsRefusedAndChangesNothing() {
        give(tight(EURUSD));
        ClientQuote tooMany = tight(EURUSD);
        tooMany.bandCount = ClientQuote.MAX_BANDS + 1;
        ClientQuote tooFew = tight(EURUSD);
        tooFew.bandCount = -1;
        assertFalse(board.onQuote(GOLD, ENGINE, tooMany, NOW));
        assertFalse(board.onQuote(GOLD, ENGINE, tooFew, NOW));
        for (int pairId : new int[] {0, -1, 29, Integer.MAX_VALUE, Integer.MIN_VALUE}) {
            assertFalse(board.onQuote(GOLD, ENGINE, quote(GOLD, pairId), NOW), "pair " + pairId);
        }
        for (int tierId : new int[] {ClientTier.HOUSE.id, -1, 5, Integer.MAX_VALUE, Integer.MIN_VALUE}) {
            assertFalse(board.onQuote(tierId, ENGINE, quote(tierId, EURUSD), NOW), "tier " + tierId);
            assertFalse(board.onQuote(GOLD, ENGINE, quote(tierId, EURUSD), NOW), "not its stream: " + tierId);
            board.onPublisherLost(tierId, ENGINE);
        }
        ask(request(RfqRequest.ANY_PAIR, MILLION));
        assertMatches("EURUSD 1000000");
    }

    @Test
    void tenBandsInAnyOrder() {
        long[] bands = new long[30];
        for (int band = 0; band < 10; band++) {
            int size = (band * 7) % 10 + 1;
            bands[3 * band] = size * MILLION;
            bands[3 * band + 1] = PRICE - size * TICK;
            bands[3 * band + 2] = PRICE + size * TICK;
        }
        give(quote(GOLD, EURUSD, bands));
        // The neighbour in the arrays must not be touched.
        give(tight(pairId("GBPUSD")));
        ask(request(EURUSD, 4 * MILLION));
        assertMatches("EURUSD 4000000", "EURUSD 5000000", "EURUSD 6000000", "EURUSD 7000000", "EURUSD 8000000",
                "EURUSD 9000000", "EURUSD 10000000");
    }

    @Test
    void bandsThatCannotBeRightAreLeftOut() {
        // With a markup and a minimum spread they would look like good prices.
        set(client.general, 5, 0, 10, 1_000 * MILLION);
        give(quote(GOLD, EURUSD,
                0, PRICE, PRICE + TICK,
                -MILLION, PRICE, PRICE + TICK,
                2 * MILLION, 0, TICK,
                3 * MILLION, -PRICE, PRICE,
                4 * MILLION, PRICE, PRICE,
                5 * MILLION, PRICE + TICK, PRICE,
                6 * MILLION, PRICE, Long.MAX_VALUE,
                7 * MILLION, Long.MIN_VALUE, Long.MAX_VALUE,
                8 * MILLION, PRICE, LastQuotes.MAX_PRICE + 1,
                9 * MILLION, PRICE, PRICE + TICK));
        ask(request(EURUSD, 1));
        assertMatches("EURUSD 9000000");
        // None left: as a withdrawal, because the one before it no longer holds.
        assertTrue(board.onQuote(GOLD, ENGINE, quote(GOLD, EURUSD, MILLION, PRICE, PRICE), NOW));
        ask(request(EURUSD, 1));
        assertNoPrice();
    }

    @Test
    void losingAnEngineRemovesWhatCameFromItOnThatTierOnly() {
        for (int publisher : new int[] {0, -1, Integer.MIN_VALUE, 12}) {
            int silver = ClientTier.SILVER.id;
            board.onQuote(GOLD, publisher, tight(EURUSD), NOW);
            board.onQuote(GOLD, publisher + 1, tight(USDJPY), NOW);
            board.onQuote(silver, publisher, quote(silver, EURUSD, MILLION, PRICE, PRICE + TICK), NOW);
            board.onPublisherLost(GOLD, publisher);
            client.tierId = GOLD;
            ask(request(RfqRequest.ANY_PAIR, MILLION));
            assertMatches("USDJPY 1000000");
            client.tierId = silver;
            ask(request(RfqRequest.ANY_PAIR, MILLION));
            assertMatches("EURUSD 1000000");
        }
    }

    @Test
    void aNewEnginesPricesStayWhenTheOldOneGoesLater() {
        board.onQuote(GOLD, 1, tight(EURUSD), NOW);
        board.onQuote(GOLD, 1, tight(USDJPY), NOW);
        board.onQuote(GOLD, 2, tight(EURUSD), NOW);
        board.onPublisherLost(GOLD, 1);
        ask(request(RfqRequest.ANY_PAIR, MILLION));
        assertMatches("EURUSD 1000000");
    }

    @Test
    void aClientWithoutAClientTierGetsNoPrice() {
        give(tight(EURUSD));
        for (int tierId : new int[] {ClientTier.HOUSE.id, -1, 5}) {
            client.tierId = tierId;
            ask(request(EURUSD, MILLION));
            assertNoPrice();
        }
    }

    @Test
    void morePairsThanAClientCanHaveSettingsForAreRefusedAtTheStart() {
        List<String> symbols = new ArrayList<>();
        for (int pairId = 1; pairId <= 28; pairId++) {
            symbols.add(PairRegistry.DEFAULT.symbol(pairId));
        }
        symbols.add("USDSEK");
        assertThrows(IllegalArgumentException.class, () -> new QuoteMatcher(new PairRegistry(symbols)));
    }

    @Test
    void allocatesNothingOnceWarm() {
        ClientQuote[] full = new ClientQuote[28];
        for (int i = 0; i < full.length; i++) {
            full[i] = quote(GOLD, i + 1, MILLION, PRICE, PRICE + (28 - i) * TICK,
                    5 * MILLION, PRICE, PRICE + 30 * TICK);
        }
        RfqRequest any = request(RfqRequest.ANY_PAIR, MILLION);
        any.maxSpreadMilliBps = 100_000;
        any.maxQuoteAgeMillis = 100;
        RfqRequest none = request(EURUSD, 100 * MILLION);
        set(client.own(USDJPY), -20, 3, 4, 10 * MILLION);
        assertEquals(0, Allocations.onceWarm(() -> {
            for (int round = 0; round < 200; round++) {
                for (ClientQuote quote : full) {
                    board.onQuote(GOLD, ENGINE, quote, NOW);
                }
                board.answer(any, client, NOW, answer);
                board.answer(none, client, NOW, answer);
                board.onPublisherLost(GOLD, ENGINE);
                board.answer(any, client, NOW, answer);
            }
        }));
    }

    private static ClientQuote tight(int pairId) {
        return quote(GOLD, pairId, MILLION, PRICE, PRICE + TICK);
    }

    private static Overlay widened(int minSpreadTicks) {
        Overlay overlay = new Overlay();
        set(overlay, 0, 0, minSpreadTicks, MILLION);
        return overlay;
    }

    private void give(ClientQuote quote) {
        assertTrue(board.onQuote(GOLD, ENGINE, quote, NOW));
    }

    private void ask(RfqRequest request) {
        assertEquals(RfqReason.NONE, request.check(PairRegistry.DEFAULT));
        board.answer(request, client, NOW, answer);
    }

    private void assertMatches(String... pairsAndBands) {
        List<String> found = new ArrayList<>();
        for (int i = 0; i < answer.matchCount; i++) {
            found.add(PairRegistry.DEFAULT.symbol(answer.pairIds[i]) + " " + answer.volumes[i]);
        }
        assertEquals(List.of(pairsAndBands), found);
        assertStatus(RfqStatus.QUOTED, RfqReason.NONE);
    }

    private void assertPrice(long bid, long ask) {
        assertStatus(RfqStatus.QUOTED, RfqReason.NONE);
        assertEquals(1, answer.matchCount);
        assertEquals(bid, answer.bids[0], "bid");
        assertEquals(ask, answer.asks[0], "ask");
    }

    private void assertNoMatch(RfqReason reason) {
        assertStatus(RfqStatus.NO_MATCH, reason);
        assertEquals(0, answer.matchCount);
    }

    private void assertNoPrice() {
        assertStatus(RfqStatus.NO_PRICE, RfqReason.NONE);
        assertEquals(0, answer.matchCount);
    }

    private void assertStatus(RfqStatus status, RfqReason reason) {
        assertEquals(status, RfqStatus.of(answer.status));
        assertEquals(reason, RfqReason.of(answer.reason));
    }
}
