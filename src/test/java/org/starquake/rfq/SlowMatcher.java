package org.starquake.rfq;

import org.starquake.codec.ClientQuote;
import org.starquake.config.ClientRecord;
import org.starquake.config.Overlay;
import org.starquake.refdata.ClientTier;
import org.starquake.refdata.CurrencyCode;
import org.starquake.refdata.PairRegistry;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Predicate;

/**
 * docs/RFQ.md, "How matches are found", written down as literally as possible: lists, fractions and sorting. Slow, and
 * shares no arithmetic with {@link QuoteMatcher}, so that the two can be compared.
 */
final class SlowMatcher {
    private static final BigInteger MAX_PRICE = BigInteger.TWO.pow(60);

    /** @param storedAt on a clock that never overflows */
    private record Band(int pairId, int publisher, long storedAt, long sequence, long volume, BigInteger bid,
                        BigInteger ask) {
        /** Spread over mid, as a fraction: two whole numbers. */
        BigInteger spread() {
            return ask.subtract(bid);
        }

        BigInteger twiceMid() {
            return ask.add(bid);
        }

        int compareCost(Band other) {
            return spread().multiply(other.twiceMid()).compareTo(other.spread().multiply(twiceMid()));
        }
    }

    record Match(int pairId, long volume, long bid, long ask, long sequence) {
    }

    /** @param sizeTies how often cost alone did not decide between neighbours in the ranking, but the band did */
    record Result(RfqStatus status, RfqReason reason, List<Match> matches, int sizeTies, int pairTies) {
    }

    private final PairRegistry pairs;
    private final Map<List<Integer>, List<Band>> lastQuotes = new HashMap<>();

    SlowMatcher(PairRegistry pairs) {
        this.pairs = pairs;
    }

    boolean onQuote(int tierId, int publisher, ClientQuote quote, long now) {
        if (tierId < ClientTier.PLATINUM.id || tierId > ClientTier.BRONZE.id || quote.tierId != tierId
                || quote.pairId < 1 || quote.pairId > pairs.maxPairId()) {
            return false;
        }
        List<Band> bands = new ArrayList<>();
        for (int i = 0; i < quote.bandCount; i++) {
            Band band = new Band(quote.pairId, publisher, now, quote.sequence, quote.volumes[i],
                    BigInteger.valueOf(quote.bids[i]), BigInteger.valueOf(quote.asks[i]));
            if (band.volume > 0 && band.bid.signum() > 0 && band.spread().signum() > 0
                    && band.ask.compareTo(MAX_PRICE) <= 0) {
                bands.add(band);
            }
        }
        lastQuotes.put(List.of(tierId, quote.pairId), bands);
        return true;
    }

    void onPublisherLost(int tierId, int publisher) {
        lastQuotes.forEach((tierAndPair, bands) -> {
            if (tierAndPair.get(0) == tierId) {
                bands.removeIf(band -> band.publisher == publisher);
            }
        });
    }

    Result answer(RfqRequest request, ClientRecord client, long now) {
        List<Band> left = new ArrayList<>();
        for (int pairId = 1; pairId <= pairs.maxPairId(); pairId++) {
            boolean fits = request.pairId == RfqRequest.ANY_PAIR
                    ? request.baseCurrency == CurrencyCode.NONE || pairs.baseCurrency(pairId) == request.baseCurrency
                    : request.pairId == pairId;
            if (fits && client.overlay(pairId).enabled) {
                for (Band band : lastQuotes.getOrDefault(List.of(client.tierId, pairId), List.of())) {
                    left.add(withOverlay(band, client.overlay(pairId)));
                }
            }
        }
        left.removeIf(band -> band.bid.signum() <= 0 || now - band.storedAt >= 2_500_000_000L);
        if (left.isEmpty()) {
            return new Result(RfqStatus.NO_PRICE, RfqReason.NONE, List.of(), 0, 0);
        }

        Map<RfqReason, Predicate<Band>> filters = Map.of(
                RfqReason.AMOUNT, band -> band.volume >= request.amount,
                RfqReason.CLIENT, band -> request.amount <= client.overlay(band.pairId).maxAmount,
                RfqReason.AGE, band -> request.maxQuoteAgeMillis == 0
                        || now - band.storedAt <= request.maxQuoteAgeMillis * 1_000_000L,
                RfqReason.SPREAD, band -> request.maxSpreadMilliBps == 0 || !isWider(band, request.maxSpreadMilliBps));
        for (RfqReason reason : List.of(RfqReason.AMOUNT, RfqReason.CLIENT, RfqReason.AGE, RfqReason.SPREAD)) {
            left = new ArrayList<>(left.stream().filter(filters.get(reason)).toList());
            if (left.isEmpty()) {
                return new Result(RfqStatus.NO_MATCH, reason, List.of(), 0, 0);
            }
        }

        left.sort(((Comparator<Band>) Band::compareCost).thenComparing(Band::volume).thenComparing(Band::pairId));
        int sizeTies = 0;
        int pairTies = 0;
        for (int i = 1; i < left.size(); i++) {
            if (left.get(i).compareCost(left.get(i - 1)) == 0) {
                if (left.get(i).volume != left.get(i - 1).volume) {
                    sizeTies++;
                } else if (left.get(i).pairId != left.get(i - 1).pairId) {
                    pairTies++;
                }
            }
        }
        return new Result(RfqStatus.QUOTED, RfqReason.NONE, left.stream().limit(request.maxResults)
                .map(band -> new Match(band.pairId, band.volume, band.bid.longValueExact(), band.ask.longValueExact(),
                        band.sequence)).toList(), sizeTies, pairTies);
    }

    private static boolean isWider(Band band, int milliBps) {
        // spread / mid in thousandths of a basis point is spread * 2 * 10^7 / twiceMid.
        return band.spread().multiply(BigInteger.valueOf(20_000_000))
                .compareTo(band.twiceMid().multiply(BigInteger.valueOf(milliBps))) > 0;
    }

    private Band withOverlay(Band band, Overlay overlay) {
        BigDecimal tick = BigDecimal.valueOf(pairs.tickUnits(band.pairId));
        BigDecimal markup = tick.multiply(BigDecimal.valueOf(overlay.markupTicks));
        BigDecimal skew = tick.multiply(BigDecimal.valueOf(overlay.skewTicks));
        BigDecimal bid = new BigDecimal(band.bid).subtract(markup).add(skew);
        BigDecimal ask = new BigDecimal(band.ask).add(markup).add(skew);
        BigDecimal missing = tick.multiply(BigDecimal.valueOf(overlay.minSpreadTicks)).subtract(ask.subtract(bid));
        if (missing.signum() > 0) {
            BigDecimal half = missing.divide(BigDecimal.TWO);
            bid = bid.subtract(half).divide(tick, 0, RoundingMode.FLOOR).multiply(tick);
            ask = ask.add(half).divide(tick, 0, RoundingMode.CEILING).multiply(tick);
        }
        return new Band(band.pairId, band.publisher, band.storedAt, band.sequence, band.volume, bid.toBigIntegerExact(),
                ask.toBigIntegerExact());
    }
}
