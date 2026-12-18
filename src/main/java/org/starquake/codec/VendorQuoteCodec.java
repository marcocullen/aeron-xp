package org.starquake.codec;

import org.agrona.DirectBuffer;
import org.agrona.MutableDirectBuffer;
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
                .instrumentType(quote.instrumentType);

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
     * Reads a message that starts with its header at {@code offset}, overwriting {@code into}.
     *
     * @throws IllegalArgumentException if the message is not a VendorQuote, or has too many levels
     */
    public void decode(DirectBuffer buffer, int offset, LadderQuote into) {
        headerDecoder.wrap(buffer, offset);
        if (headerDecoder.templateId() != VendorQuoteDecoder.TEMPLATE_ID) {
            throw new IllegalArgumentException("not a VendorQuote, templateId=" + headerDecoder.templateId());
        }
        decoder.wrapAndApplyHeader(buffer, offset, headerDecoder);

        long quoteId = decoder.quoteId();
        long sourceTimeNanos = decoder.sourceTimeNanos();
        int pairId = decoder.pairId();
        int lpId = decoder.lpId();
        var instrumentType = decoder.instrumentType();

        // The group follows the fixed fields, and each next() advances the decoder's position through the message.
        VendorQuoteDecoder.LevelsDecoder levels = decoder.levels();
        int levelCount = levels.count();
        checkLevelCount(levelCount);

        // Nothing is written to the target until the message has been accepted.
        into.quoteId = quoteId;
        into.sourceTimeNanos = sourceTimeNanos;
        into.pairId = pairId;
        into.lpId = lpId;
        into.instrumentType = instrumentType;
        into.levelCount = levelCount;
        for (int i = 0; i < levelCount; i++) {
            levels.next();
            into.volumes[i] = levels.volume();
            into.bids[i] = levels.bid();
            into.asks[i] = levels.ask();
        }
    }

    private static void checkLevelCount(int levelCount) {
        if (levelCount > LadderQuote.MAX_LEVELS) {
            throw new IllegalArgumentException("too many levels: " + levelCount);
        }
    }
}
