package org.starquake.engine;

import org.starquake.config.ProductConfigs;
import org.starquake.config.TierConfig;
import org.starquake.refdata.ClientTier;

import java.util.ArrayDeque;
import java.util.HashMap;
import java.util.Map;
import java.util.Queue;
import java.util.function.Consumer;

/** Configuration for tests. As with the real one, a change is only seen once it has been applied. */
final class FakeConfigs implements ProductConfigs {
    private final Map<Integer, TierConfig> live = new HashMap<>();
    private final Queue<TierConfig> waiting = new ArrayDeque<>();
    private long revision = 100;

    /** Shows the market as it is, rounded, and sends every change. */
    static TierConfig open(int pairId, ClientTier tier) {
        TierConfig config = new TierConfig();
        config.pairId = pairId;
        config.tierId = tier.id;
        config.enabled = true;
        config.maxSpreadTicks = TierConfig.MAX_SPREAD_TICKS;
        config.maxVolume = TierConfig.MAX_VOLUME;
        return config;
    }

    /** Starts from what was set last, or from {@link #open}. */
    TierConfig change(int pairId, ClientTier tier, Consumer<TierConfig> edit) {
        TierConfig config = open(pairId, tier);
        TierConfig before = live.get(key(pairId, tier.id));
        if (before != null) {
            config.copyFrom(before);
        }
        edit.accept(config);
        config.revision = ++revision;
        waiting.add(config);
        return config;
    }

    /** The same values once more. Allocates nothing. */
    void repeat(TierConfig config) {
        waiting.add(config);
    }

    @Override
    public TierConfig get(int pairId, int tierId) {
        return live.get(key(pairId, tierId));
    }

    @Override
    public int applyChanges(ChangeListener listener) {
        int applied = 0;
        for (TierConfig change = waiting.poll(); change != null; change = waiting.poll()) {
            TierConfig config = live.computeIfAbsent(key(change.pairId, change.tierId), key -> new TierConfig());
            config.copyFrom(change);
            listener.onConfigChanged(config);
            applied++;
        }
        return applied;
    }

    /** Small enough that boxing it allocates nothing. */
    private static int key(int pairId, int tierId) {
        return pairId * ClientTier.COUNT + tierId;
    }
}
