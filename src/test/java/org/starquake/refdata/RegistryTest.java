package org.starquake.refdata;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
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
    void refusesACodeOfTheWrongLength() {
        assertThrows(IllegalArgumentException.class, () -> PairRegistry.key("EUR"));
        assertThrows(IllegalArgumentException.class, () -> LpRegistry.key("LPAAA"));
    }
}
