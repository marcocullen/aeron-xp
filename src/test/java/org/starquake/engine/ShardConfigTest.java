package org.starquake.engine;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class ShardConfigTest {
    @Test
    void givesOwnedPairsDenseSlots() {
        ShardConfig shard = new ShardConfig(1, 7, 2);

        assertEquals(0, shard.slotOf(7));
        assertEquals(1, shard.slotOf(2));
        assertEquals(7, shard.pairIdOf(0));
        assertEquals(2, shard.slotCount());
        for (int unowned : new int[] {-5, 0, 1, 8, Integer.MAX_VALUE}) {
            assertEquals(ShardConfig.NOT_OWNED, shard.slotOf(unowned));
        }
    }

    @Test
    void rejectsBadConfiguration() {
        assertThrows(IllegalArgumentException.class, () -> new ShardConfig(1));
        assertThrows(IllegalArgumentException.class, () -> new ShardConfig(1, 2, 2));
        assertThrows(IllegalArgumentException.class, () -> new ShardConfig(1, 0));
    }
}
