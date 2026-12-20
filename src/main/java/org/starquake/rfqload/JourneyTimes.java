package org.starquake.rfqload;

import org.starquake.rfq.PriceJourney;

import java.util.SplittableRandom;

/**
 * From vendor to client, for the best match of each answer of one tier. Parts of different answers do not add up to
 * anything, so besides the percentiles it keeps some whole answers, picked evenly from all, and gives the one nearest
 * the median.
 */
final class JourneyTimes {
    private static final int SAMPLES = 1_000;

    final Times whole = new Times();
    final Times withoutWaits = new Times();
    private final PriceJourney[] samples = new PriceJourney[SAMPLES];
    private final SplittableRandom random;
    private long count;

    JourneyTimes(SplittableRandom random) {
        this.random = random;
        for (int i = 0; i < SAMPLES; i++) {
            samples[i] = new PriceJourney();
        }
    }

    void record(PriceJourney journey) {
        whole.record(journey.wholeNanos());
        withoutWaits.record(journey.withoutWaitsNanos());
        // The n-th replaces one of the thousand with a chance of 1000 / n. Then all have had the same chance to stay.
        long at = count < SAMPLES ? count : random.nextLong(count + 1);
        count++;
        if (at < SAMPLES) {
            copy(journey, samples[(int) at]);
        }
    }

    /** The answer whose whole time is nearest the median, or null without answers. */
    PriceJourney typical() {
        long median = whole.percentile(50);
        PriceJourney nearest = null;
        for (int i = 0; i < Math.min(count, SAMPLES); i++) {
            if (nearest == null || Math.abs(samples[i].wholeNanos() - median)
                    < Math.abs(nearest.wholeNanos() - median)) {
                nearest = samples[i];
            }
        }
        return nearest;
    }

    String toJson() {
        PriceJourney one = typical();
        return "{\"wholeNanos\":" + whole.toJson() + ",\"withoutWaitsNanos\":" + withoutWaits.toJson()
                + ",\"oneAnswer\":" + (one == null ? "null" : "{\"marketToEngineNanos\":" + one.marketToEngineNanos
                + ",\"pricingNanos\":" + one.pricingNanos + ",\"throttleNanos\":" + one.throttleNanos
                + ",\"toServiceNanos\":" + one.toServiceNanos + ",\"shelfNanos\":" + one.shelfNanos
                + ",\"answeringNanos\":" + one.answeringNanos + ",\"flightNanos\":" + one.flightNanos
                + ",\"wholeNanos\":" + one.wholeNanos() + ",\"withoutWaitsNanos\":" + one.withoutWaitsNanos() + "}")
                + "}";
    }

    private static void copy(PriceJourney from, PriceJourney to) {
        to.marketToEngineNanos = from.marketToEngineNanos;
        to.pricingNanos = from.pricingNanos;
        to.throttleNanos = from.throttleNanos;
        to.toServiceNanos = from.toServiceNanos;
        to.shelfNanos = from.shelfNanos;
        to.answeringNanos = from.answeringNanos;
        to.flightNanos = from.flightNanos;
    }
}
