package org.starquake.engine;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.stream.IntStream;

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

    @Test
    void readsAListThatMayHoldRanges() {
        ShardConfig shard = ShardConfig.parse(4, "1,2,5-9,28");

        assertEquals(4, shard.instanceId());
        assertEquals(List.of(1, 2, 5, 6, 7, 8, 9, 28),
                IntStream.range(0, shard.slotCount()).map(shard::pairIdOf).boxed().toList());
        assertEquals(28, ShardConfig.parse(1, "1-28").slotCount());
        assertEquals(1, ShardConfig.parse(1, "3-3").slotCount());
    }

    @Test
    void rejectsAListItCannotRead() {
        for (String text : List.of("", "a", "1,", "1-", "-3", "9-5", "1-2-3", "0-3", "1,,2", "1-3,2", "1 - 3")) {
            assertThrows(IllegalArgumentException.class, () -> ShardConfig.parse(1, text), text);
        }
    }
}
