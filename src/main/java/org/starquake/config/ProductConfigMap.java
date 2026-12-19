package org.starquake.config;

import org.agrona.MutableDirectBuffer;
import org.agrona.collections.Int2ObjectHashMap;
import org.agrona.concurrent.MessageHandler;
import org.agrona.concurrent.ringbuffer.OneToOneRingBuffer;
import org.starquake.codec.DecodeResult;
import org.starquake.refdata.ClientTier;

/**
 * The pricing thread's own copy of the configuration. It shares nothing but the ring with the config thread, which has
 * already checked all that is in it.
 *
 * <p>Every value the map will ever hold is made at the start and then updated in place. One whose revision is still 0 has
 * not been heard of.
 */
final class ProductConfigMap implements ProductConfigs {
    static final int MESSAGE_TYPE = 1;
    /** A change costs the pricing thread a decode and a price, so a burst is spread over duty cycles. */
    static final int CHANGES_PER_CALL = 10;

    private final OneToOneRingBuffer ring;
    private final Int2ObjectHashMap<TierConfig> configs = new Int2ObjectHashMap<>();
    private final TierConfigCodec codec = new TierConfigCodec();
    private final TierConfig received = new TierConfig();
    // Kept in a field, because a new lambda for each call would allocate.
    private final MessageHandler onMessage = this::onMessage;
    private ChangeListener listener;

    ProductConfigMap(OneToOneRingBuffer ring, int maxPairId) {
        this.ring = ring;
        for (int pairId = 1; pairId <= maxPairId; pairId++) {
            for (int tierId = 0; tierId < ClientTier.COUNT; tierId++) {
                configs.put(key(pairId, tierId), new TierConfig());
            }
        }
    }

    @Override
    public TierConfig get(int pairId, int tierId) {
        TierConfig config = configs.get(key(pairId, tierId));
        return config == null || config.revision == 0 ? null : config;
    }

    @Override
    public int applyChanges(ChangeListener listener) {
        this.listener = listener;
        return ring.read(onMessage, CHANGES_PER_CALL);
    }

    private void onMessage(int type, MutableDirectBuffer buffer, int index, int length) {
        if (codec.decode(buffer, index, length, received) == DecodeResult.OK) {
            TierConfig config = configs.get(key(received.pairId, received.tierId));
            config.copyFrom(received);
            listener.onConfigChanged(config);
        }
    }

    private static int key(int pairId, int tierId) {
        return pairId << 8 | tierId;
    }
}
