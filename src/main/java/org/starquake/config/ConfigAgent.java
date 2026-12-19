package org.starquake.config;

import io.aeron.Subscription;
import io.aeron.logbuffer.FragmentHandler;
import io.aeron.logbuffer.Header;
import org.agrona.DirectBuffer;
import org.agrona.concurrent.Agent;
import org.agrona.concurrent.ringbuffer.OneToOneRingBuffer;
import org.starquake.codec.DecodeResult;
import org.starquake.refdata.ClientTier;

/**
 * Runs on the config thread. It reads what the control service sends, and puts in the ring only what the pricing thread
 * must act on: good, and newer than what it was given before. The service repeats itself, so nearly everything ends
 * here.
 */
final class ConfigAgent implements Agent, FragmentHandler {
    private static final int FRAGMENT_LIMIT = 50;

    private final Subscription subscription;
    private final OneToOneRingBuffer ring;
    private final int maxPairId;
    private final ConfigCounters counters;

    private final TierConfigCodec codec = new TierConfigCodec();
    private final TierConfig config = new TierConfig();
    /** The revision last put in the ring, by pair and tier. 0 for none, so only a positive one is ever newer. */
    private final long[][] forwarded;

    ConfigAgent(Subscription subscription, OneToOneRingBuffer ring, int maxPairId, ConfigCounters counters) {
        this.subscription = subscription;
        this.ring = ring;
        this.maxPairId = maxPairId;
        this.counters = counters;
        forwarded = new long[maxPairId + 1][ClientTier.COUNT];
    }

    @Override
    public int doWork() {
        return subscription.poll(this, FRAGMENT_LIMIT);
    }

    @Override
    public void onFragment(DirectBuffer buffer, int offset, int length, Header header) {
        counters.received.incrementOrdered();
        if (codec.decode(buffer, offset, length, config) != DecodeResult.OK) {
            counters.malformed.incrementOrdered();
        } else if (config.pairId < 1 || config.pairId > maxPairId || !ClientTier.isKnown(config.tierId)
                || config.check() != ConfigProblem.NONE) {
            counters.refused.incrementOrdered();
        } else if (config.revision <= forwarded[config.pairId][config.tierId]) {
            counters.notNewer.incrementOrdered();
        } else if (!forward()) {
            // Not remembered as forwarded, so the next repeat is still news.
            counters.ringFull.incrementOrdered();
        } else {
            forwarded[config.pairId][config.tierId] = config.revision;
            counters.forwarded.incrementOrdered();
        }
    }

    private boolean forward() {
        int index = ring.tryClaim(ProductConfigMap.MESSAGE_TYPE, TierConfigCodec.ENCODED_LENGTH);
        if (index < 0) {
            return false;
        }
        codec.encode(config, ring.buffer(), index);
        ring.commit(index);
        return true;
    }

    @Override
    public String roleName() {
        return "config";
    }
}
