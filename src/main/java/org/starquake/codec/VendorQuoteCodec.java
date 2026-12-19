package org.starquake.codec;

import org.agrona.DirectBuffer;
import org.agrona.MutableDirectBuffer;
import org.starquake.sbe.GroupSizeEncodingDecoder;
import org.starquake.sbe.InstrumentType;
import org.starquake.sbe.MessageHeaderDecoder;
import org.starquake.sbe.MessageHeaderEncoder;
import org.starquake.sbe.VendorQuoteDecoder;
import org.starquake.sbe.VendorQuoteEncoder;

/**
 * Moves a {@link LadderQuote} to and from the SBE wire format using the generated flyweights.
 *
 * <p>Not thread safe: give each thread its own instance.
 */
public final class VendorQuoteCodec {
    // A flyweight holds no message data, only a buffer reference and a position. So we create each one once and
    // re-point it ("wrap") at every message.
    private final MessageHeaderEncoder headerEncoder = new MessageHeaderEncoder();
    private final MessageHeaderDecoder headerDecoder = new MessageHeaderDecoder();
    private final VendorQuoteEncoder encoder = new VendorQuoteEncoder();
    private final VendorQuoteDecoder decoder = new VendorQuoteDecoder();
    private final GroupSizeEncodingDecoder groupDecoder = new GroupSizeEncodingDecoder();

    /** The bytes {@link #encode} writes for a quote with this many levels, header included. */
    public static int encodedLength(int levelCount) {
        return MessageHeaderEncoder.ENCODED_LENGTH
                + VendorQuoteEncoder.BLOCK_LENGTH
                + VendorQuoteEncoder.LevelsEncoder.sbeHeaderSize()
                + levelCount * VendorQuoteEncoder.LevelsEncoder.sbeBlockLength();
    }

    /**
     * Writes the message header followed by the quote, starting at {@code offset}.
     *
     * @return the number of bytes written, header included
     * @throws IllegalArgumentException if {@code quote.levelCount} is more than {@link LadderQuote#MAX_LEVELS}
     */
    public int encode(LadderQuote quote, MutableDirectBuffer buffer, int offset) {
        // Validate before writing, so a bad quote never leaves half a message in the buffer.
        checkLevelCount(quote.levelCount);

        encoder.wrapAndApplyHeader(buffer, offset, headerEncoder)
                .quoteId(quote.quoteId)
                .sourceTimeNanos(quote.sourceTimeNanos)
                .pairId(quote.pairId)
                .lpId(quote.lpId)
                .instrumentType(quote.instrumentType)
                .feedId(quote.feedId)
                .vendorSession(quote.vendorSession)
                .streamSequence(quote.streamSequence)
                .receiveTimeNanos(quote.receiveTimeNanos)
                .sendTimeNanos(quote.sendTimeNanos);

        // The count goes on the wire ahead of the entries, so it has to be known up front.
        VendorQuoteEncoder.LevelsEncoder levels = encoder.levelsCount(quote.levelCount);
        for (int i = 0; i < quote.levelCount; i++) {
            levels.next()
                    .volume(quote.volumes[i])
                    .bid(quote.bids[i])
                    .ask(quote.asks[i]);
        }

        return MessageHeaderEncoder.ENCODED_LENGTH + encoder.encodedLength();
    }

    /**
     * Reads a message of {@code length} bytes that starts with its header at {@code offset}, overwriting {@code into}.
     * It does not throw on bad input: that is expected data, to be counted and dropped.
     *
     * @return {@link DecodeResult#OK}, or why the message was rejected, in which case {@code into} is untouched
     */
    public DecodeResult decode(DirectBuffer buffer, int offset, int length, LadderQuote into) {
        DecodeResult result = check(buffer, offset, length);
        if (result != DecodeResult.OK) {
            return result;
        }
        decoder.wrapAndApplyHeader(buffer, offset, headerDecoder);

        long quoteId = decoder.quoteId();
        long sourceTimeNanos = decoder.sourceTimeNanos();
        int pairId = decoder.pairId();
        int lpId = decoder.lpId();
        InstrumentType instrumentType = decoder.instrumentType();
        int feedId = decoder.feedId();
        int vendorSession = decoder.vendorSession();
        long streamSequence = decoder.streamSequence();
        long receiveTimeNanos = decoder.receiveTimeNanos();
        long sendTimeNanos = decoder.sendTimeNanos();

        // The group follows the fixed fields, and each next() advances the decoder's position through the message.
        VendorQuoteDecoder.LevelsDecoder levels = decoder.levels();
        int levelCount = levels.count();

        // Nothing is written to the target until the message has been accepted.
        into.quoteId = quoteId;
        into.sourceTimeNanos = sourceTimeNanos;
        into.pairId = pairId;
        into.lpId = lpId;
        into.instrumentType = instrumentType;
        into.feedId = feedId;
        into.vendorSession = vendorSession;
        into.streamSequence = streamSequence;
        into.receiveTimeNanos = receiveTimeNanos;
        into.sendTimeNanos = sendTimeNanos;
        into.levelCount = levelCount;
        for (int i = 0; i < levelCount; i++) {
            levels.next();
            into.volumes[i] = levels.volume();
            into.bids[i] = levels.bid();
            into.asks[i] = levels.ask();
        }
        return DecodeResult.OK;
    }

    /** Everything that could make the generated decoder throw or read past the message is ruled out here. */
    private DecodeResult check(DirectBuffer buffer, int offset, int length) {
        if (length < MessageHeaderDecoder.ENCODED_LENGTH) {
            return DecodeResult.TOO_SHORT;
        }
        headerDecoder.wrap(buffer, offset);
        if (headerDecoder.schemaId() != VendorQuoteDecoder.SCHEMA_ID) {
            return DecodeResult.WRONG_SCHEMA;
        }
        if (headerDecoder.templateId() != VendorQuoteDecoder.TEMPLATE_ID) {
            return DecodeResult.WRONG_TEMPLATE;
        }

        // A newer schema version may have a longer block, never a shorter one. This also turns away version 0, which did
        // not say where or when a quote came from.
        int blockLength = headerDecoder.blockLength();
        int groupStart = MessageHeaderDecoder.ENCODED_LENGTH + blockLength;
        int entriesStart = groupStart + GroupSizeEncodingDecoder.ENCODED_LENGTH;
        if (blockLength < VendorQuoteDecoder.BLOCK_LENGTH || length < entriesStart) {
            return DecodeResult.TOO_SHORT;
        }

        decoder.wrapAndApplyHeader(buffer, offset, headerDecoder);
        if (decoder.instrumentTypeRaw() > InstrumentType.NDF.value()) {
            return DecodeResult.BAD_INSTRUMENT_TYPE;
        }

        groupDecoder.wrap(buffer, offset + groupStart);
        int levelCount = groupDecoder.numInGroup();
        int levelLength = groupDecoder.blockLength();
        if (levelCount > LadderQuote.MAX_LEVELS) {
            return DecodeResult.TOO_MANY_LEVELS;
        }
        if (levelLength < VendorQuoteDecoder.LevelsDecoder.sbeBlockLength()
                || length < entriesStart + levelCount * levelLength) {
            return DecodeResult.TOO_SHORT;
        }
        return DecodeResult.OK;
    }

    private static void checkLevelCount(int levelCount) {
        if (levelCount > LadderQuote.MAX_LEVELS) {
            throw new IllegalArgumentException("too many levels: " + levelCount);
        }
    }
}
