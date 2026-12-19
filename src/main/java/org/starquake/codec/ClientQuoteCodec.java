package org.starquake.codec;

import org.agrona.DirectBuffer;
import org.agrona.MutableDirectBuffer;
import org.starquake.sbe.ClientQuoteDecoder;
import org.starquake.sbe.ClientQuoteEncoder;
import org.starquake.sbe.GroupSizeEncodingDecoder;
import org.starquake.sbe.MessageHeaderDecoder;
import org.starquake.sbe.MessageHeaderEncoder;

/**
 * Moves a {@link ClientQuote} to and from the SBE wire format. It works the same way as {@link VendorQuoteCodec}.
 *
 * <p>Not thread safe: give each thread its own instance.
 */
public final class ClientQuoteCodec {
    private final MessageHeaderEncoder headerEncoder = new MessageHeaderEncoder();
    private final MessageHeaderDecoder headerDecoder = new MessageHeaderDecoder();
    private final ClientQuoteEncoder encoder = new ClientQuoteEncoder();
    private final ClientQuoteDecoder decoder = new ClientQuoteDecoder();
    private final GroupSizeEncodingDecoder groupDecoder = new GroupSizeEncodingDecoder();

    /** The bytes {@link #encode} writes for a quote with this many bands, header included. */
    public static int encodedLength(int bandCount) {
        return MessageHeaderEncoder.ENCODED_LENGTH
                + ClientQuoteEncoder.BLOCK_LENGTH
                + ClientQuoteEncoder.BandsEncoder.sbeHeaderSize()
                + bandCount * ClientQuoteEncoder.BandsEncoder.sbeBlockLength();
    }

    /**
     * Writes the message header followed by the quote, starting at {@code offset}.
     *
     * @return the number of bytes written, header included
     * @throws IllegalArgumentException if {@code quote.bandCount} is more than {@link ClientQuote#MAX_BANDS}
     */
    public int encode(ClientQuote quote, MutableDirectBuffer buffer, int offset) {
        // Validate before writing, so a bad quote never leaves half a message in the buffer.
        if (quote.bandCount > ClientQuote.MAX_BANDS) {
            throw new IllegalArgumentException("too many bands: " + quote.bandCount);
        }

        encoder.wrapAndApplyHeader(buffer, offset, headerEncoder)
                .sequence(quote.sequence)
                .sendTimeNanos(quote.sendTimeNanos)
                .newestReceiveTimeNanos(quote.newestReceiveTimeNanos)
                .pairId(quote.pairId)
                .configRevision(quote.configRevision)
                .tierId((short) quote.tierId)
                .sendReason((short) quote.sendReason)
                .newestSourceTimeNanos(quote.newestSourceTimeNanos)
                .heldNanos(quote.heldNanos);

        ClientQuoteEncoder.BandsEncoder bands = encoder.bandsCount(quote.bandCount);
        for (int i = 0; i < quote.bandCount; i++) {
            bands.next()
                    .volume(quote.volumes[i])
                    .bid(quote.bids[i])
                    .ask(quote.asks[i]);
        }

        return MessageHeaderEncoder.ENCODED_LENGTH + encoder.encodedLength();
    }

    /**
     * Reads a message of {@code length} bytes that starts with its header at {@code offset}, overwriting {@code into}.
     * It does not throw on bad input.
     *
     * @return {@link DecodeResult#OK}, or why the message was rejected, in which case {@code into} is untouched
     */
    public DecodeResult decode(DirectBuffer buffer, int offset, int length, ClientQuote into) {
        DecodeResult result = check(buffer, offset, length);
        if (result != DecodeResult.OK) {
            return result;
        }
        decoder.wrapAndApplyHeader(buffer, offset, headerDecoder);
        into.sequence = decoder.sequence();
        into.sendTimeNanos = decoder.sendTimeNanos();
        into.newestReceiveTimeNanos = decoder.newestReceiveTimeNanos();
        into.pairId = decoder.pairId();
        into.configRevision = decoder.configRevision();
        into.tierId = decoder.tierId();
        into.sendReason = decoder.sendReason();
        into.newestSourceTimeNanos = decoder.newestSourceTimeNanos();
        into.heldNanos = decoder.heldNanos();

        ClientQuoteDecoder.BandsDecoder bands = decoder.bands();
        into.bandCount = bands.count();
        for (int i = 0; i < into.bandCount; i++) {
            bands.next();
            into.volumes[i] = bands.volume();
            into.bids[i] = bands.bid();
            into.asks[i] = bands.ask();
        }
        return DecodeResult.OK;
    }

    /** Everything that could make the generated decoder throw or read past the message is ruled out here. */
    private DecodeResult check(DirectBuffer buffer, int offset, int length) {
        if (length < MessageHeaderDecoder.ENCODED_LENGTH) {
            return DecodeResult.TOO_SHORT;
        }
        headerDecoder.wrap(buffer, offset);
        if (headerDecoder.schemaId() != ClientQuoteDecoder.SCHEMA_ID) {
            return DecodeResult.WRONG_SCHEMA;
        }
        if (headerDecoder.templateId() != ClientQuoteDecoder.TEMPLATE_ID) {
            return DecodeResult.WRONG_TEMPLATE;
        }

        // A newer schema version may have a longer block, never a shorter one.
        int blockLength = headerDecoder.blockLength();
        int groupStart = MessageHeaderDecoder.ENCODED_LENGTH + blockLength;
        int entriesStart = groupStart + GroupSizeEncodingDecoder.ENCODED_LENGTH;
        if (blockLength < ClientQuoteDecoder.BLOCK_LENGTH || length < entriesStart) {
            return DecodeResult.TOO_SHORT;
        }

        groupDecoder.wrap(buffer, offset + groupStart);
        int bandCount = groupDecoder.numInGroup();
        int bandLength = groupDecoder.blockLength();
        if (bandCount > ClientQuote.MAX_BANDS) {
            return DecodeResult.TOO_MANY_LEVELS;
        }
        if (bandLength < ClientQuoteDecoder.BandsDecoder.sbeBlockLength()
                || length < entriesStart + bandCount * bandLength) {
            return DecodeResult.TOO_SHORT;
        }
        return DecodeResult.OK;
    }
}
