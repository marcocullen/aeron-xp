package org.starquake.rfq;

import org.starquake.refdata.CurrencyCode;
import org.starquake.refdata.PairRegistry;

/** What a client asks for. Mutable and pre-allocated. */
public final class RfqRequest {
    public static final int MAX_RESULTS = RfqAnswer.MAX_MATCHES;
    public static final int ANY_PAIR = 0;

    /** The client's own, echoed in the answer. Unique within its session. */
    public long requestId;
    /** Who asks. Its record has the tier, so a request cannot name one. */
    public int clientId;
    /** One pair, or {@link #ANY_PAIR}. */
    public int pairId;
    /** A {@link CurrencyCode}: only pairs with this base currency. {@link CurrencyCode#NONE} for any. Not with a pair. */
    public int baseCurrency;
    /** {@link Side#id}. */
    public int side;
    /** In base currency. */
    public long amount;
    /** The widest spread wanted, in thousandths of a basis point, or 0 for no limit. */
    public int maxSpreadMilliBps;
    /** The oldest quote wanted, by when the service received it, or 0 for the service's own limit. */
    public int maxQuoteAgeMillis;
    public int maxResults;

    public void copyFrom(RfqRequest other) {
        requestId = other.requestId;
        clientId = other.clientId;
        pairId = other.pairId;
        baseCurrency = other.baseCurrency;
        side = other.side;
        amount = other.amount;
        maxSpreadMilliBps = other.maxSpreadMilliBps;
        maxQuoteAgeMillis = other.maxQuoteAgeMillis;
        maxResults = other.maxResults;
    }

    /**
     * The first field that is unknown or out of range, or {@link RfqReason#NONE}. A client id that is out of range is not
     * for here: nobody has it, so it is an {@link RfqStatus#UNKNOWN_CLIENT}.
     */
    public RfqReason check(PairRegistry pairs) {
        if (pairId < 0 || pairId > pairs.maxPairId()) {
            return RfqReason.PAIR;
        }
        if (baseCurrency != CurrencyCode.NONE && (pairId != ANY_PAIR || !pairs.isBaseCurrency(baseCurrency))) {
            return RfqReason.BASE_CURRENCY;
        }
        if (!Side.isKnown(side)) {
            return RfqReason.SIDE;
        }
        if (amount <= 0) {
            return RfqReason.AMOUNT;
        }
        if (maxSpreadMilliBps < 0) {
            return RfqReason.SPREAD;
        }
        if (maxQuoteAgeMillis < 0) {
            return RfqReason.AGE;
        }
        if (maxResults < 1 || maxResults > MAX_RESULTS) {
            return RfqReason.MAX_RESULTS;
        }
        return RfqReason.NONE;
    }
}
