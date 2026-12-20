package org.starquake.gateway;

import org.starquake.refdata.PairRegistry;
import org.starquake.rfq.PriceJourney;
import org.starquake.rfq.RfqAnswer;
import org.starquake.rfq.RfqReason;
import org.starquake.rfq.RfqStatus;

import java.util.ArrayList;
import java.util.List;

/**
 * An answer as the page gets it, in the shape of {@code answer} in {@code dashboard/sample-rfq.json}. Unlike {@link RfqAnswer}
 * it can be handed to another thread.
 *
 * @param reason        null if there is none
 * @param gatewayNanos  all the time in the gateway
 * @param roundTripNanos the part of it over Aeron, for the attempt that was answered
 * @param serviceNanos  the part of that inside the instance
 */
record QuoteAnswer(String status, String reason, int instance, int clientId, long clientRevision, int attempts,
                   long gatewayNanos, long roundTripNanos, long serviceNanos, List<Match> matches) {
    /** The largest whole number that JavaScript holds without rounding, 2^53 - 1. */
    static final long MAX_WHOLE = (1L << 53) - 1;
    private static final double MILLI_BPS = 1e7;

    /**
     * @param costMilliBps half the spread over the middle, by which the service ranks
     * @param ageNanos     how long ago the instance stored the quote, when the gateway had the answer. If the clocks do not
     *                     compare, at most that long ago: never less, because no price may look younger than it is
     * @param journey      null if the clocks do not compare
     */
    record Match(String pair, long tickUnits, long amount, long bid, long ask, long costMilliBps, long sequence,
                 long configRevision, long ageNanos, Journey journey) {
    }

    /** {@link PriceJourney}, which says what each is. */
    record Journey(long marketToEngineNanos, long pricingNanos, long throttleNanos, long toServiceNanos,
                   long shelfNanos, long answeringNanos, long flightNanos) {
    }

    /**
     * Without {@link #gatewayNanos}, which nobody knows yet.
     *
     * @param receivedNanos  when we had it, on our clock
     * @param roundTripNanos over Aeron
     * @throws IllegalArgumentException if something in it would be shown wrong: a pair we do not know, or a number that a
     *                                  browser would round
     */
    static QuoteAnswer of(RfqAnswer answer, long receivedNanos, long roundTripNanos, int attempts, PairRegistry pairs) {
        long serviceNanos = answer.sendTimeNanos - answer.startTimeNanos;
        // Our clock and the instance's are the same one if the answer left there after we asked and before we had it. An
        // instance on another machine does not know that we are not on its own.
        long flightNanos = receivedNanos - answer.sendTimeNanos;
        long mostFlightNanos = roundTripNanos - serviceNanos;
        boolean clocksCompare = flightNanos >= 0 && flightNanos <= mostFlightNanos;
        if (!RfqStatus.isKnown(answer.status) || !RfqReason.isKnown(answer.reason)) {
            throw new IllegalArgumentException("status " + answer.status + ", reason " + answer.reason);
        }
        List<Match> matches = new ArrayList<>();
        PriceJourney journey = new PriceJourney();
        for (int i = 0; i < answer.matchCount; i++) {
            int pairId = answer.pairIds[i];
            if (pairId < 1 || pairId > pairs.maxPairId()) {
                throw new IllegalArgumentException("pair " + pairId);
            }
            long bid = whole(answer.bids[i]);
            long ask = whole(answer.asks[i]);
            matches.add(new Match(pairs.symbol(pairId), pairs.tickUnits(pairId), whole(answer.volumes[i]), bid, ask,
                    Math.round(MILLI_BPS * (ask - bid) / (ask + bid)), whole(answer.quoteSequences[i]),
                    whole(answer.configRevisions[i]),
                    whole(answer.sendTimeNanos - answer.storeTimeNanos[i] + (clocksCompare ? flightNanos : mostFlightNanos)),
                    clocksCompare && journey.of(answer, i, receivedNanos) ? journey(journey) : null));
        }
        RfqReason reason = RfqReason.of(answer.reason);
        return new QuoteAnswer(RfqStatus.of(answer.status).name(), reason == RfqReason.NONE ? null : reason.name(),
                answer.instanceId, answer.clientId, whole(answer.clientRevision), attempts, 0, whole(roundTripNanos),
                whole(serviceNanos), matches);
    }

    private static Journey journey(PriceJourney from) {
        return new Journey(whole(from.marketToEngineNanos), whole(from.pricingNanos), whole(from.throttleNanos),
                whole(from.toServiceNanos), whole(from.shelfNanos), whole(from.answeringNanos), whole(from.flightNanos));
    }

    /** A price that a browser rounds without a word would be a wrong price. */
    private static long whole(long value) {
        if (value > MAX_WHOLE || value < -MAX_WHOLE) {
            throw new IllegalArgumentException("more than a browser can hold: " + value);
        }
        return value;
    }

    QuoteAnswer withGatewayNanos(long nanos) {
        return new QuoteAnswer(status, reason, instance, clientId, clientRevision, attempts, nanos, roundTripNanos,
                serviceNanos, matches);
    }
}
