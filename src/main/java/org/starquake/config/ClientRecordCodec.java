package org.starquake.config;

import org.agrona.DirectBuffer;
import org.agrona.MutableDirectBuffer;
import org.starquake.codec.DecodeResult;
import org.starquake.config.sbe.ClientRecordDecoder;
import org.starquake.config.sbe.ClientRecordEncoder;
import org.starquake.config.sbe.GroupSizeEncodingDecoder;
import org.starquake.config.sbe.MessageHeaderDecoder;
import org.starquake.config.sbe.MessageHeaderEncoder;

import java.nio.ByteOrder;

/**
 * Moves a {@link ClientRecord} to and from the SBE wire format. It does not judge the values: {@link ClientRecord#check}
 * does.
 *
 * <p>Not thread safe: give each thread its own instance.
 */
public final class ClientRecordCodec {
    private static final int PAIR_LENGTH = ClientRecordDecoder.PairsDecoder.sbeBlockLength();
    private static final int NAME_HEADER_LENGTH = ClientRecordDecoder.nameHeaderLength();

    /** The longest record there can be, header included. A test makes sure that it fits in one packet. */
    public static final int MAX_ENCODED_LENGTH = encodedLength(ClientRecord.MAX_PAIRS, ClientRecord.MAX_NAME_BYTES);

    private final MessageHeaderEncoder headerEncoder = new MessageHeaderEncoder();
    private final MessageHeaderDecoder headerDecoder = new MessageHeaderDecoder();
    private final GroupSizeEncodingDecoder groupDecoder = new GroupSizeEncodingDecoder();
    private final ClientRecordEncoder encoder = new ClientRecordEncoder();
    private final ClientRecordDecoder decoder = new ClientRecordDecoder();

    private static int encodedLength(int pairCount, int nameLength) {
        return MessageHeaderEncoder.ENCODED_LENGTH + ClientRecordEncoder.BLOCK_LENGTH
                + ClientRecordEncoder.PairsEncoder.sbeHeaderSize() + pairCount * PAIR_LENGTH
                + NAME_HEADER_LENGTH + nameLength;
    }

    /** The bytes {@link #encode} writes for this record, header included. */
    public static int encodedLength(ClientRecord record) {
        return encodedLength(pairCount(record), record.nameLength());
    }

    private static int pairCount(ClientRecord record) {
        int count = 0;
        for (int pairId = 1; pairId <= ClientRecord.MAX_PAIRS; pairId++) {
            if (record.hasOwn(pairId)) {
                count++;
            }
        }
        return count;
    }

    /** @return the number of bytes written, header included */
    public int encode(ClientRecord record, MutableDirectBuffer buffer, int offset) {
        Overlay general = record.general;
        encoder.wrapAndApplyHeader(buffer, offset, headerEncoder)
                .revision(record.revision)
                .maxAmount(general.maxAmount)
                .markupTicks(general.markupTicks)
                .skewTicks(general.skewTicks)
                .minSpreadTicks(general.minSpreadTicks)
                .clientId(record.clientId)
                .maxRequestsPerSecond(record.maxRequestsPerSecond)
                .tierId((short) record.tierId)
                .enabled((short) (general.enabled ? 1 : 0));
        ClientRecordEncoder.PairsEncoder pairs = encoder.pairsCount(pairCount(record));
        for (int pairId = 1; pairId <= ClientRecord.MAX_PAIRS; pairId++) {
            if (record.hasOwn(pairId)) {
                Overlay own = record.overlay(pairId);
                pairs.next()
                        .maxAmount(own.maxAmount)
                        .markupTicks(own.markupTicks)
                        .skewTicks(own.skewTicks)
                        .minSpreadTicks(own.minSpreadTicks)
                        .pairId(pairId)
                        .enabled((short) (own.enabled ? 1 : 0));
            }
        }
        encoder.putName(record.nameBytes(), 0, record.nameLength());
        return MessageHeaderEncoder.ENCODED_LENGTH + encoder.encodedLength();
    }

    /**
     * Reads a message of {@code length} bytes that starts with its header. It does not throw on bad input.
     *
     * @return {@link DecodeResult#OK}, or why the message was rejected, in which case {@code into} is untouched
     */
    public DecodeResult decode(DirectBuffer buffer, int offset, int length, ClientRecord into) {
        DecodeResult result = check(buffer, offset, length);
        if (result != DecodeResult.OK) {
            return result;
        }
        decoder.wrapAndApplyHeader(buffer, offset, headerDecoder);
        into.revision = decoder.revision();
        into.clientId = decoder.clientId();
        into.tierId = decoder.tierId();
        into.maxRequestsPerSecond = decoder.maxRequestsPerSecond();
        Overlay general = into.general;
        general.enabled = decoder.enabled() == 1;
        general.markupTicks = decoder.markupTicks();
        general.skewTicks = decoder.skewTicks();
        general.minSpreadTicks = decoder.minSpreadTicks();
        general.maxAmount = decoder.maxAmount();

        into.removeAllOwn();
        ClientRecordDecoder.PairsDecoder pairs = decoder.pairs();
        while (pairs.hasNext()) {
            pairs.next();
            Overlay own = into.own(pairs.pairId());
            own.enabled = pairs.enabled() == 1;
            own.markupTicks = pairs.markupTicks();
            own.skewTicks = pairs.skewTicks();
            own.minSpreadTicks = pairs.minSpreadTicks();
            own.maxAmount = pairs.maxAmount();
        }
        into.nameLength(decoder.getName(into.nameBytes(), 0, ClientRecord.MAX_NAME_BYTES));
        return DecodeResult.OK;
    }

    /** Everything that could make the generated decoder throw or read past the message is ruled out here. */
    private DecodeResult check(DirectBuffer buffer, int offset, int length) {
        if (length < MessageHeaderDecoder.ENCODED_LENGTH) {
            return DecodeResult.TOO_SHORT;
        }
        headerDecoder.wrap(buffer, offset);
        if (headerDecoder.schemaId() != ClientRecordDecoder.SCHEMA_ID) {
            return DecodeResult.WRONG_SCHEMA;
        }
        if (headerDecoder.templateId() != ClientRecordDecoder.TEMPLATE_ID) {
            return DecodeResult.WRONG_TEMPLATE;
        }
        int blockLength = headerDecoder.blockLength();
        int groupStart = MessageHeaderDecoder.ENCODED_LENGTH + blockLength;
        int pairsStart = groupStart + GroupSizeEncodingDecoder.ENCODED_LENGTH;
        if (blockLength < ClientRecordDecoder.BLOCK_LENGTH || length < pairsStart) {
            return DecodeResult.TOO_SHORT;
        }
        groupDecoder.wrap(buffer, offset + groupStart);
        int pairCount = groupDecoder.numInGroup();
        int pairLength = groupDecoder.blockLength();
        int nameStart = pairsStart + pairCount * pairLength + NAME_HEADER_LENGTH;
        if (pairLength < PAIR_LENGTH || length < nameStart) {
            return DecodeResult.TOO_SHORT;
        }
        // Each pair at most once. There are fewer than 64, so one long remembers them.
        long seen = 0;
        for (int i = 0; i < pairCount; i++) {
            int pairId = buffer.getInt(offset + pairsStart + i * pairLength
                    + ClientRecordDecoder.PairsDecoder.pairIdEncodingOffset(), ByteOrder.LITTLE_ENDIAN);
            if (pairId < 1 || pairId > ClientRecord.MAX_PAIRS || (seen & 1L << pairId) != 0) {
                return DecodeResult.BAD_PAIR;
            }
            seen |= 1L << pairId;
        }
        int nameLength = buffer.getByte(offset + nameStart - NAME_HEADER_LENGTH) & 0xFF;
        if (nameLength > ClientRecord.MAX_NAME_BYTES) {
            return DecodeResult.NAME_TOO_LONG;
        }
        return length < nameStart + nameLength ? DecodeResult.TOO_SHORT : DecodeResult.OK;
    }
}
