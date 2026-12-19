package org.starquake.rfq;

import org.agrona.DirectBuffer;
import org.agrona.MutableDirectBuffer;
import org.starquake.codec.DecodeResult;
import org.starquake.rfq.sbe.MessageHeaderDecoder;
import org.starquake.rfq.sbe.MessageHeaderEncoder;
import org.starquake.rfq.sbe.QuoteRequestDecoder;
import org.starquake.rfq.sbe.QuoteRequestEncoder;

/**
 * Moves an {@link RfqRequest} to and from the SBE wire format. It does not judge the values: {@link RfqRequest#check} does.
 *
 * <p>Not thread safe: give each thread its own instance.
 */
public final class RfqRequestCodec {
    /** Every message has this length, header included. */
    public static final int ENCODED_LENGTH = MessageHeaderEncoder.ENCODED_LENGTH + QuoteRequestEncoder.BLOCK_LENGTH;

    private final MessageHeaderEncoder headerEncoder = new MessageHeaderEncoder();
    private final MessageHeaderDecoder headerDecoder = new MessageHeaderDecoder();
    private final QuoteRequestEncoder encoder = new QuoteRequestEncoder();
    private final QuoteRequestDecoder decoder = new QuoteRequestDecoder();

    /**
     * The side and the number of results have one byte each. One that does not fit becomes 0, which is never allowed, rather
     * than some other number that is.
     */
    public void encode(RfqRequest request, MutableDirectBuffer buffer, int offset) {
        encoder.wrapAndApplyHeader(buffer, offset, headerEncoder)
                .requestId(request.requestId)
                .amount(request.amount)
                .clientId(request.clientId)
                .pairId(request.pairId)
                .baseCurrency(request.baseCurrency)
                .maxSpreadMilliBps(request.maxSpreadMilliBps)
                .maxQuoteAgeMillis(request.maxQuoteAgeMillis)
                .side(oneByte(request.side))
                .maxResults(oneByte(request.maxResults));
    }

    private static short oneByte(int value) {
        return (short) (value < 0 || value > 254 ? 0 : value);
    }

    /** @return {@link DecodeResult#OK}, or why the message was rejected, in which case {@code into} is untouched */
    public DecodeResult decode(DirectBuffer buffer, int offset, int length, RfqRequest into) {
        if (length < MessageHeaderDecoder.ENCODED_LENGTH) {
            return DecodeResult.TOO_SHORT;
        }
        headerDecoder.wrap(buffer, offset);
        if (headerDecoder.schemaId() != QuoteRequestDecoder.SCHEMA_ID) {
            return DecodeResult.WRONG_SCHEMA;
        }
        if (headerDecoder.templateId() != QuoteRequestDecoder.TEMPLATE_ID) {
            return DecodeResult.WRONG_TEMPLATE;
        }
        if (headerDecoder.blockLength() < QuoteRequestDecoder.BLOCK_LENGTH || length < ENCODED_LENGTH) {
            return DecodeResult.TOO_SHORT;
        }
        decoder.wrapAndApplyHeader(buffer, offset, headerDecoder);
        into.requestId = decoder.requestId();
        into.amount = decoder.amount();
        into.clientId = decoder.clientId();
        into.pairId = decoder.pairId();
        into.baseCurrency = decoder.baseCurrency();
        into.maxSpreadMilliBps = decoder.maxSpreadMilliBps();
        into.maxQuoteAgeMillis = decoder.maxQuoteAgeMillis();
        into.side = decoder.side();
        into.maxResults = decoder.maxResults();
        return DecodeResult.OK;
    }
}
