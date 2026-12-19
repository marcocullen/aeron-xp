package org.starquake.config;

import org.agrona.DirectBuffer;
import org.agrona.MutableDirectBuffer;
import org.starquake.codec.DecodeResult;
import org.starquake.config.sbe.ClientListStateDecoder;
import org.starquake.config.sbe.ClientListStateEncoder;
import org.starquake.config.sbe.MessageHeaderDecoder;
import org.starquake.config.sbe.MessageHeaderEncoder;

/**
 * Moves a {@link ClientListState} to and from the SBE wire format.
 *
 * <p>Not thread safe: give each thread its own instance.
 */
public final class ClientListStateCodec {
    /** Every message has this length, header included. */
    public static final int ENCODED_LENGTH = MessageHeaderEncoder.ENCODED_LENGTH + ClientListStateEncoder.BLOCK_LENGTH;

    private final MessageHeaderEncoder headerEncoder = new MessageHeaderEncoder();
    private final MessageHeaderDecoder headerDecoder = new MessageHeaderDecoder();
    private final ClientListStateEncoder encoder = new ClientListStateEncoder();
    private final ClientListStateDecoder decoder = new ClientListStateDecoder();

    public void encode(ClientListState state, MutableDirectBuffer buffer, int offset) {
        encoder.wrapAndApplyHeader(buffer, offset, headerEncoder)
                .digest(state.digest)
                .clientCount(state.clientCount)
                .instanceId(state.instanceId)
                .ready((short) (state.ready ? 1 : 0));
    }

    /**
     * @return {@link DecodeResult#OK}, or why the message was rejected, in which case {@code into} is untouched. On the
     *         control service's stream it is {@link DecodeResult#WRONG_TEMPLATE} for a {@link ClientRecord}, and the other
     *         way round
     */
    public DecodeResult decode(DirectBuffer buffer, int offset, int length, ClientListState into) {
        if (length < MessageHeaderDecoder.ENCODED_LENGTH) {
            return DecodeResult.TOO_SHORT;
        }
        headerDecoder.wrap(buffer, offset);
        if (headerDecoder.schemaId() != ClientListStateDecoder.SCHEMA_ID) {
            return DecodeResult.WRONG_SCHEMA;
        }
        if (headerDecoder.templateId() != ClientListStateDecoder.TEMPLATE_ID) {
            return DecodeResult.WRONG_TEMPLATE;
        }
        if (headerDecoder.blockLength() < ClientListStateDecoder.BLOCK_LENGTH || length < ENCODED_LENGTH) {
            return DecodeResult.TOO_SHORT;
        }
        decoder.wrapAndApplyHeader(buffer, offset, headerDecoder);
        into.digest = decoder.digest();
        into.clientCount = decoder.clientCount();
        into.instanceId = decoder.instanceId();
        into.ready = decoder.ready() == 1;
        return DecodeResult.OK;
    }
}
