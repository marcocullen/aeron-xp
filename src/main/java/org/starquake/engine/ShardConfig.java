package org.starquake.engine;

import java.util.Arrays;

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
