package org.starquake.engine;

import org.starquake.config.ProductConfigs;
import org.starquake.refdata.ClientTier;

import java.util.List;

/**
 * What a pair goes through when its turn comes, as far as it can be exchanged.
 *
 * @param publishers one per tier, in the order of {@link ClientTier#id}
 */
public record PricingSteps(Aggregator aggregator, ProductConfigs configs, List<QuotePublisher> publishers) {
    public PricingSteps {
        publishers = List.copyOf(publishers);
        if (publishers.size() != ClientTier.COUNT) {
            throw new IllegalArgumentException("one publisher per tier is needed, not " + publishers.size());
        }
    }
}
