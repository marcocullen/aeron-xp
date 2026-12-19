package org.starquake.engine;

/** What happens to a pair when its turn comes, in order. Each step has its own reason to change. */
public record PricingSteps(Aggregator aggregator, Pricer pricer, QuotePublisher publisher) {
}
