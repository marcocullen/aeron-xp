package org.starquake.rfq;

import org.agrona.DirectBuffer;
import org.agrona.MutableDirectBuffer;
import org.starquake.codec.DecodeResult;
import org.starquake.rfq.sbe.GroupSizeEncodingDecoder;
import org.starquake.rfq.sbe.MessageHeaderDecoder;
import org.starquake.rfq.sbe.MessageHeaderEncoder;
import org.starquake.rfq.sbe.QuoteAnswerDecoder;
import org.starquake.rfq.sbe.QuoteAnswerEncoder;

/**
 * Moves an {@link RfqAnswer} to and from the SBE wire format. It does not judge the values, so check
 * {@link RfqStatus#isKnown} before using a status that came from elsewhere.
 *
 * <p>Not thread safe: give each thread its own instance.
 */
public final class RfqAnswerCodec {
    /** The longest answer there can be, header included. A test makes sure that it fits in one packet. */
    public static final int MAX_ENCODED_LENGTH = encodedLength(RfqAnswer.MAX_MATCHES);

    private final MessageHeaderEncoder headerEncoder = new MessageHeaderEncoder();
    private final MessageHeaderDecoder headerDecoder = new MessageHeaderDecoder();
    private final GroupSizeEncodingDecoder groupDecoder = new GroupSizeEncodingDecoder();
    private final QuoteAnswerEncoder encoder = new QuoteAnswerEncoder();
    private final QuoteAnswerDecoder decoder = new QuoteAnswerDecoder();

    /** The bytes {@link #encode} writes for an answer with this many matches, header included. */
    public static int encodedLength(int matchCount) {
        return MessageHeaderEncoder.ENCODED_LENGTH + QuoteAnswerEncoder.BLOCK_LENGTH
                + QuoteAnswerEncoder.MatchesEncoder.sbeHeaderSize()
                + matchCount * QuoteAnswerEncoder.MatchesEncoder.sbeBlockLength();
    }

    /**
     * @return the number of bytes written, header included
     * @throws IllegalArgumentException if {@code answer.matchCount} is more than {@link RfqAnswer#MAX_MATCHES}
     */
    public int encode(RfqAnswer answer, MutableDirectBuffer buffer, int offset) {
        if (answer.matchCount > RfqAnswer.MAX_MATCHES) {
            throw new IllegalArgumentException("too many matches: " + answer.matchCount);
        }
        encoder.wrapAndApplyHeader(buffer, offset, headerEncoder)
                .requestId(answer.requestId)
                .clientRevision(answer.clientRevision)
                .startTimeNanos(answer.startTimeNanos)
                .sendTimeNanos(answer.sendTimeNanos)
                .clientId(answer.clientId)
                .instanceId(answer.instanceId)
                .status((short) answer.status)
                .reason((short) answer.reason);
        QuoteAnswerEncoder.MatchesEncoder matches = encoder.matchesCount(answer.matchCount);
        for (int i = 0; i < answer.matchCount; i++) {
            matches.next()
                    .volume(answer.volumes[i])
                    .bid(answer.bids[i])
                    .ask(answer.asks[i])
                    .quoteSequence(answer.quoteSequences[i])
                    .configRevision(answer.configRevisions[i])
                    .newestSourceTimeNanos(answer.newestSourceTimeNanos[i])
                    .newestReceiveTimeNanos(answer.newestReceiveTimeNanos[i])
                    .quoteSendTimeNanos(answer.quoteSendTimeNanos[i])
                    .storeTimeNanos(answer.storeTimeNanos[i])
                    .heldNanos(answer.heldNanos[i])
                    .pairId(answer.pairIds[i]);
        }
        return MessageHeaderEncoder.ENCODED_LENGTH + encoder.encodedLength();
    }

    /** @return {@link DecodeResult#OK}, or why the message was rejected, in which case {@code into} is untouched */
    public DecodeResult decode(DirectBuffer buffer, int offset, int length, RfqAnswer into) {
        DecodeResult result = check(buffer, offset, length);
        if (result != DecodeResult.OK) {
            return result;
        }
        decoder.wrapAndApplyHeader(buffer, offset, headerDecoder);
        into.requestId = decoder.requestId();
        into.clientRevision = decoder.clientRevision();
        into.startTimeNanos = decoder.startTimeNanos();
        into.sendTimeNanos = decoder.sendTimeNanos();
        into.clientId = decoder.clientId();
        into.instanceId = decoder.instanceId();
        into.status = decoder.status();
        into.reason = decoder.reason();
        QuoteAnswerDecoder.MatchesDecoder matches = decoder.matches();
        into.matchCount = matches.count();
        for (int i = 0; i < into.matchCount; i++) {
            matches.next();
            into.volumes[i] = matches.volume();
            into.bids[i] = matches.bid();
            into.asks[i] = matches.ask();
            into.quoteSequences[i] = matches.quoteSequence();
            into.configRevisions[i] = matches.configRevision();
            into.newestSourceTimeNanos[i] = matches.newestSourceTimeNanos();
            into.newestReceiveTimeNanos[i] = matches.newestReceiveTimeNanos();
            into.quoteSendTimeNanos[i] = matches.quoteSendTimeNanos();
            into.storeTimeNanos[i] = matches.storeTimeNanos();
            into.heldNanos[i] = matches.heldNanos();
            into.pairIds[i] = matches.pairId();
        }
        return DecodeResult.OK;
    }

    /** Everything that could make the generated decoder throw or read past the message is ruled out here. */
    private DecodeResult check(DirectBuffer buffer, int offset, int length) {
        if (length < MessageHeaderDecoder.ENCODED_LENGTH) {
            return DecodeResult.TOO_SHORT;
        }
        headerDecoder.wrap(buffer, offset);
        if (headerDecoder.schemaId() != QuoteAnswerDecoder.SCHEMA_ID) {
            return DecodeResult.WRONG_SCHEMA;
        }
        if (headerDecoder.templateId() != QuoteAnswerDecoder.TEMPLATE_ID) {
            return DecodeResult.WRONG_TEMPLATE;
        }
        int blockLength = headerDecoder.blockLength();
        int groupStart = MessageHeaderDecoder.ENCODED_LENGTH + blockLength;
        int matchesStart = groupStart + GroupSizeEncodingDecoder.ENCODED_LENGTH;
        if (blockLength < QuoteAnswerDecoder.BLOCK_LENGTH || length < matchesStart) {
            return DecodeResult.TOO_SHORT;
        }
        groupDecoder.wrap(buffer, offset + groupStart);
        int matchCount = groupDecoder.numInGroup();
        int matchLength = groupDecoder.blockLength();
        if (matchCount > RfqAnswer.MAX_MATCHES) {
            return DecodeResult.TOO_MANY_LEVELS;
        }
        if (matchLength < QuoteAnswerDecoder.MatchesDecoder.sbeBlockLength()
                || length < matchesStart + matchCount * matchLength) {
            return DecodeResult.TOO_SHORT;
        }
        return DecodeResult.OK;
    }
}
