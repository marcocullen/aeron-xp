package org.starquake.feed;

import io.aeron.Publication;
import io.aeron.Subscription;
import io.aeron.logbuffer.BufferClaim;
import io.aeron.logbuffer.FragmentHandler;
import io.aeron.logbuffer.Header;
import org.agrona.DirectBuffer;
import org.agrona.concurrent.Agent;
import org.starquake.codec.LadderQuote;
import org.starquake.codec.VendorQuoteCodec;
import org.starquake.vendor.sbe.GroupSizeEncodingDecoder;
import org.starquake.vendor.sbe.MessageHeaderDecoder;
import org.starquake.vendor.sbe.VendorTickDecoder;

/**
 * Reads the vendor stream, translates each tick and publishes it in our format. It never waits for a consumer: a quote
 * the publication will not take is counted and dropped, because a newer one is on its way.
 */
public final class FeedHandlerAgent implements Agent, FragmentHandler {
    private static final int FRAGMENT_LIMIT = 10;
    private static final long NO_SEQUENCE_YET = -1;

    private final Subscription subscription;
    private final Publication publication;
    private final VendorMapper mapper;
    private final FeedCounters counters;

    private final MessageHeaderDecoder header = new MessageHeaderDecoder();
    private final VendorTickDecoder tick = new VendorTickDecoder();
    private final GroupSizeEncodingDecoder bandsHeader = new GroupSizeEncodingDecoder();
    private final LadderQuote quote = new LadderQuote();
    private final VendorQuoteCodec codec = new VendorQuoteCodec();
    private final BufferClaim claim = new BufferClaim();

    private long expectedSequence = NO_SEQUENCE_YET;

    public FeedHandlerAgent(Subscription subscription, Publication publication, VendorMapper mapper,
                            FeedCounters counters) {
        this.subscription = subscription;
        this.publication = publication;
        this.mapper = mapper;
        this.counters = counters;
    }

    @Override
    public int doWork() {
        // A vendor tick is far smaller than the MTU, so it is never fragmented and needs no FragmentAssembler.
        return subscription.poll(this, FRAGMENT_LIMIT);
    }

    @Override
    public void onFragment(DirectBuffer buffer, int offset, int length, Header aeronHeader) {
        counters.received.increment();
        if (!isCompleteTick(buffer, offset, length)) {
            counters.malformed.increment();
            return;
        }
        tick.wrapAndApplyHeader(buffer, offset, header);

        // Before mapping: a tick we reject still arrived, so it is not a gap.
        trackSequence(tick.sequence());

        switch (mapper.map(tick, quote)) {
            case OK -> publish();
            case UNKNOWN_SYMBOL -> counters.unknownSymbol.increment();
            case UNKNOWN_LP -> counters.unknownLp.increment();
            case BAD_PRICE -> counters.badPrice.increment();
            case TOO_MANY_BANDS -> counters.tooManyBands.increment();
        }
    }

    private boolean isCompleteTick(DirectBuffer buffer, int offset, int length) {
        if (length < MessageHeaderDecoder.ENCODED_LENGTH) {
            return false;
        }
        header.wrap(buffer, offset);
        if (header.schemaId() != VendorTickDecoder.SCHEMA_ID || header.templateId() != VendorTickDecoder.TEMPLATE_ID) {
            return false;
        }
        int blockLength = header.blockLength();
        int groupStart = MessageHeaderDecoder.ENCODED_LENGTH + blockLength;
        int entriesStart = groupStart + GroupSizeEncodingDecoder.ENCODED_LENGTH;
        if (blockLength < VendorTickDecoder.BLOCK_LENGTH || length < entriesStart) {
            return false;
        }
        bandsHeader.wrap(buffer, offset + groupStart);
        int bandLength = bandsHeader.blockLength();
        return bandLength >= VendorTickDecoder.BandsDecoder.sbeBlockLength()
                && length >= entriesStart + (long) bandsHeader.numInGroup() * bandLength;
    }

    private void trackSequence(long sequence) {
        if (expectedSequence != NO_SEQUENCE_YET) {
            if (sequence > expectedSequence) {
                counters.ticksMissed.getAndAdd(sequence - expectedSequence);
            } else if (sequence < expectedSequence) {
                counters.sequenceResets.increment();
            }
        }
        expectedSequence = sequence + 1;
    }

    private void publish() {
        int length = VendorQuoteCodec.encodedLength(quote.levelCount);
        long result = publication.tryClaim(length, claim);
        if (result == Publication.ADMIN_ACTION) {
            result = publication.tryClaim(length, claim);
        }

        if (result > 0) {
            // Encode straight into the log: no intermediate buffer and no copy.
            codec.encode(quote, claim.buffer(), claim.offset());
            claim.commit();
            counters.published.increment();
        } else if (result == Publication.BACK_PRESSURED || result == Publication.ADMIN_ACTION) {
            counters.backPressured.increment();
        } else {
            counters.notConnected.increment();
        }
    }

    @Override
    public String roleName() {
        return "feed-handler";
    }
}
