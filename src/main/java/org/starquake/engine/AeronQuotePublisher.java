package org.starquake.engine;

import io.aeron.Publication;
import io.aeron.logbuffer.BufferClaim;
import org.agrona.concurrent.NanoClock;
import org.starquake.codec.ClientQuote;
import org.starquake.codec.ClientQuoteCodec;

/**
 * Sends one tier's quotes to whoever is subscribed to its stream, and numbers them. With nobody there every quote is
 * refused, which is what we want: they are tried again, so the first client to arrive is sent current prices at once.
 */
public final class AeronQuotePublisher implements QuotePublisher {
    private final Publication publication;
    private final NanoClock clock;
    private final PricingCounters counters;
    private final ClientQuoteCodec codec = new ClientQuoteCodec();
    private final BufferClaim claim = new BufferClaim();
    private long sentCount;

    public AeronQuotePublisher(Publication publication, NanoClock clock, PricingCounters counters) {
        this.publication = publication;
        this.clock = clock;
        this.counters = counters;
    }

    @Override
    public boolean publish(ClientQuote quote) {
        int length = ClientQuoteCodec.encodedLength(quote.bandCount);
        long result = publication.tryClaim(length, claim);
        if (result == Publication.ADMIN_ACTION) {
            // Aeron was only moving to its next buffer. The second attempt normally succeeds.
            result = publication.tryClaim(length, claim);
        }
        if (result <= 0) {
            if (result == Publication.BACK_PRESSURED || result == Publication.ADMIN_ACTION) {
                counters.clientBackPressured.incrementOrdered();
            } else {
                counters.clientNotConnected.incrementOrdered();
            }
            return false;
        }
        // Only now is it certain to go out, so a refused quote leaves no hole in the sequence.
        quote.sequence = ++sentCount;
        quote.sendTimeNanos = clock.nanoTime();
        codec.encode(quote, claim.buffer(), claim.offset());
        claim.commit();
        return true;
    }
}
