package org.starquake.refdata;

import org.junit.jupiter.api.Test;

import java.util.HashSet;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;

class RegistryTest {
    @Test
    void knowsTheSimulatedPairs() {
        assertEquals(1, PairRegistry.DEFAULT.pairId(PairRegistry.key("EURUSD")));
        assertEquals(4, PairRegistry.DEFAULT.pairId(PairRegistry.key("AUDUSD")));
        assertEquals(PairRegistry.UNKNOWN, PairRegistry.DEFAULT.pairId(PairRegistry.key("EURUSE")));
    }

    @Test
    void knowsTheSimulatedLps() {
        assertEquals(1, LpRegistry.DEFAULT.lpId(LpRegistry.key("LPAA")));
        assertEquals(3, LpRegistry.DEFAULT.lpId(LpRegistry.key("LPCC")));
        assertEquals(LpRegistry.UNKNOWN, LpRegistry.DEFAULT.lpId(LpRegistry.key("LPZZ")));
    }

    @Test
    void hasEveryCrossOfTheEightMajorsOnce() {
        Set<Set<String>> crosses = new HashSet<>();
        for (int pairId = 1; pairId <= PairRegistry.DEFAULT.maxPairId(); pairId++) {
            String symbol = PairRegistry.DEFAULT.symbol(pairId);
            assertEquals(pairId, PairRegistry.DEFAULT.pairId(PairRegistry.key(symbol)));
            crosses.add(Set.of(symbol.substring(0, 3), symbol.substring(3)));
        }
        assertEquals(28, PairRegistry.DEFAULT.maxPairId());
        assertEquals(28, crosses.size());
    }

    @Test
    void aTickIsATenthOfAPip() {
        assertEquals(1_000, PairRegistry.DEFAULT.tickUnits(1));
        assertEquals(100_000, PairRegistry.DEFAULT.tickUnits(3), "the yen's pip is a hundred times larger");
    }

    @Test
    void aTierIsFoundByItsId() {
        for (ClientTier tier : ClientTier.values()) {
            assertEquals(tier, ClientTier.of(tier.id));
        }
        assertFalse(ClientTier.isKnown(-1));
        assertFalse(ClientTier.isKnown(ClientTier.COUNT));
    }

    @Test
    void refusesACodeOfTheWrongLength() {
        assertThrows(IllegalArgumentException.class, () -> PairRegistry.key("EUR"));
        assertThrows(IllegalArgumentException.class, () -> LpRegistry.key("LPAAA"));
    }

    @Test
    void knowsTheCurrencyThatAmountsAreIn() {
        PairRegistry pairs = PairRegistry.DEFAULT;
        assertEquals(CurrencyCode.of("EUR"), pairs.baseCurrency(1));
        assertEquals(CurrencyCode.of("CHF"), pairs.baseCurrency(pairs.maxPairId()));
        assertTrue(pairs.isBaseCurrency(CurrencyCode.of("USD")));
        assertFalse(pairs.isBaseCurrency(CurrencyCode.of("JPY")), "only ever the other currency");
        assertFalse(pairs.isBaseCurrency(CurrencyCode.NONE));
    }
}
