package org.starquake.rfq;

import org.starquake.codec.ClientQuote;
import org.starquake.config.ClientRecord;
import org.starquake.config.Overlay;
import org.starquake.refdata.ClientTier;
import org.starquake.refdata.PairRegistry;

/** Quotes, clients and requests for tests of the price board. */
final class Boards {
    static final int GOLD = ClientTier.GOLD.id;
    static final int EURUSD = pairId("EURUSD");
    static final int USDJPY = pairId("USDJPY");

    private Boards() {
    }

    static int pairId(String symbol) {
        return PairRegistry.DEFAULT.pairId(PairRegistry.key(symbol));
    }

    /** @param volumesBidsAsks three for each band */
    static ClientQuote quote(int tierId, int pairId, long... volumesBidsAsks) {
        ClientQuote quote = new ClientQuote();
        quote.tierId = tierId;
        quote.pairId = pairId;
        quote.bandCount = volumesBidsAsks.length / 3;
        for (int band = 0; band < quote.bandCount; band++) {
            quote.volumes[band] = volumesBidsAsks[3 * band];
            quote.bids[band] = volumesBidsAsks[3 * band + 1];
            quote.asks[band] = volumesBidsAsks[3 * band + 2];
        }
        return quote;
    }

    /** One that sees the tier's price as it is, up to 1 billion. */
    static ClientRecord client(int tierId) {
        ClientRecord client = new ClientRecord();
        client.clientId = 7;
        client.tierId = tierId;
        client.revision = 1;
        client.maxRequestsPerSecond = 100;
        set(client.general, 0, 0, 1, 1_000_000_000);
        return client;
    }

    static void set(Overlay overlay, int markup, int skew, int minSpread, long maxAmount) {
        overlay.enabled = true;
        overlay.markupTicks = markup;
        overlay.skewTicks = skew;
        overlay.minSpreadTicks = minSpread;
        overlay.maxAmount = maxAmount;
    }

    /** Two-way, as many results as there can be, no other wishes. */
    static RfqRequest request(int pairId, long amount) {
        RfqRequest request = new RfqRequest();
        request.clientId = 7;
        request.pairId = pairId;
        request.side = Side.TWO_WAY.id;
        request.amount = amount;
        request.maxResults = RfqRequest.MAX_RESULTS;
        return request;
    }
}
