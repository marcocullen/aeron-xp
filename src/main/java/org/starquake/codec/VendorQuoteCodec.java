package org.starquake.codec;

import org.agrona.DirectBuffer;
import org.agrona.MutableDirectBuffer;

/**
 * Moves a {@link LadderQuote} to and from the SBE wire format using the generated flyweights in
 * {@code org.starquake.sbe} (run {@code ./gradlew generateSbe} to see them).
 *
 * <p>Not thread safe: give each thread its own instance.
 */
public final class VendorQuoteCodec {
    // Your turn: which flyweights does this class need, and how often should they be created?

    /**
     * Writes the message header followed by the quote, starting at {@code offset}.
     *
     * @return the number of bytes written, header included
     * @throws IllegalArgumentException if {@code quote.levelCount} is more than {@link LadderQuote#MAX_LEVELS}
     */
    public int encode(LadderQuote quote, MutableDirectBuffer buffer, int offset) {
        throw new UnsupportedOperationException("your turn");
    }

    /**
     * Reads a message that starts with its header at {@code offset}, overwriting {@code into}.
     *
     * @throws IllegalArgumentException if the message is not a VendorQuote, or has too many levels
     */
    public void decode(DirectBuffer buffer, int offset, LadderQuote into) {
        throw new UnsupportedOperationException("your turn");
    }
}
