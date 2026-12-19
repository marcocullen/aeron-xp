package org.starquake.engine;

import java.util.Arrays;
import java.util.stream.IntStream;

/**
 * The pairs one pricing instance owns. Each gets a dense slot index, so per-pair state lives in plain arrays. Read only
 * after construction.
 */
public final class ShardConfig {
    public static final int NOT_OWNED = -1;

    private final int instanceId;
    private final int[] pairIds;
    private final int[] slotByPairId;

    public ShardConfig(int instanceId, int... ownedPairIds) {
        if (ownedPairIds.length == 0) {
            throw new IllegalArgumentException("a shard needs at least one pair");
        }
        this.instanceId = instanceId;
        this.pairIds = ownedPairIds.clone();

        int maxPairId = 0;
        for (int pairId : pairIds) {
            if (pairId <= 0) {
                throw new IllegalArgumentException("pair id must be positive: " + pairId);
            }
            maxPairId = Math.max(maxPairId, pairId);
        }
        slotByPairId = new int[maxPairId + 1];
        Arrays.fill(slotByPairId, NOT_OWNED);
        for (int slot = 0; slot < pairIds.length; slot++) {
            if (slotByPairId[pairIds[slot]] != NOT_OWNED) {
                throw new IllegalArgumentException("duplicate pair id: " + pairIds[slot]);
            }
            slotByPairId[pairIds[slot]] = slot;
        }
    }

    /** @param pairIds a list that may hold ranges, such as {@code 1-28} or {@code 1,2,5-9} */
    public static ShardConfig parse(int instanceId, String pairIds) {
        return new ShardConfig(instanceId,
                Arrays.stream(pairIds.split(",", -1)).flatMapToInt(ShardConfig::range).toArray());
    }

    private static IntStream range(String text) {
        String[] ends = text.split("-", -1);
        try {
            int first = Integer.parseInt(ends[0]);
            int last = Integer.parseInt(ends[ends.length - 1]);
            if (ends.length <= 2 && first <= last) {
                return IntStream.rangeClosed(first, last);
            }
        } catch (NumberFormatException e) {
            // Reported below, like every other mistake.
        }
        throw new IllegalArgumentException("not a pair id or a range of them: '" + text + "'");
    }

    /** @return the pair's slot, or {@link #NOT_OWNED}. Safe for any value off the wire. */
    public int slotOf(int pairId) {
        return pairId >= 0 && pairId < slotByPairId.length ? slotByPairId[pairId] : NOT_OWNED;
    }

    public int pairIdOf(int slot) {
        return pairIds[slot];
    }

    public int slotCount() {
        return pairIds.length;
    }

    public int instanceId() {
        return instanceId;
    }
}
