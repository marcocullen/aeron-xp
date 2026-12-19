package org.starquake.config;

import org.agrona.DirectBuffer;
import org.agrona.MutableDirectBuffer;
import org.starquake.codec.DecodeResult;
import org.starquake.config.sbe.MessageHeaderDecoder;
import org.starquake.config.sbe.MessageHeaderEncoder;
import org.starquake.config.sbe.TierConfigDecoder;
import org.starquake.config.sbe.TierConfigEncoder;

/**
 * Moves a {@link TierConfig} to and from the SBE wire format. It does not judge the values: {@link TierConfig#check} does.
 *
 * <p>Not thread safe: give each thread its own instance.
 */
public final class TierConfigCodec {
    /** Every message has this length, header included. */
    public static final int ENCODED_LENGTH = MessageHeaderEncoder.ENCODED_LENGTH + TierConfigEncoder.BLOCK_LENGTH;

    private final MessageHeaderEncoder headerEncoder = new MessageHeaderEncoder();
    private final MessageHeaderDecoder headerDecoder = new MessageHeaderDecoder();
    private final TierConfigEncoder encoder = new TierConfigEncoder();
    private final TierConfigDecoder decoder = new TierConfigDecoder();

    public void encode(TierConfig config, MutableDirectBuffer buffer, int offset) {
        encoder.wrapAndApplyHeader(buffer, offset, headerEncoder)
                .revision(config.revision)
                .maxVolume(config.maxVolume)
                .pairId(config.pairId)
                .minSpreadTicks(config.minSpreadTicks)
                .maxSpreadTicks(config.maxSpreadTicks)
                .skewTicks(config.skewTicks)
                .intervalMicros(config.intervalMicros)
                .breakoutMilliBps(config.breakoutMilliBps)
                .breakoutFloorMicros(config.breakoutFloorMicros)
                .tierId((short) config.tierId)
                .enabled((short) (config.enabled ? 1 : 0));
        for (int band = 0; band < config.markupTicks.length; band++) {
            encoder.markupTicks(band, config.markupTicks[band]);
        }
    }

    /** @return {@link DecodeResult#OK}, or why the message was rejected, in which case {@code into} is untouched */
    public DecodeResult decode(DirectBuffer buffer, int offset, int length, TierConfig into) {
        if (length < MessageHeaderDecoder.ENCODED_LENGTH) {
            return DecodeResult.TOO_SHORT;
        }
        headerDecoder.wrap(buffer, offset);
        if (headerDecoder.schemaId() != TierConfigDecoder.SCHEMA_ID) {
            return DecodeResult.WRONG_SCHEMA;
        }
        if (headerDecoder.templateId() != TierConfigDecoder.TEMPLATE_ID) {
            return DecodeResult.WRONG_TEMPLATE;
        }
        if (headerDecoder.blockLength() < TierConfigDecoder.BLOCK_LENGTH || length < ENCODED_LENGTH) {
            return DecodeResult.TOO_SHORT;
        }
        decoder.wrapAndApplyHeader(buffer, offset, headerDecoder);
        into.revision = decoder.revision();
        into.maxVolume = decoder.maxVolume();
        into.pairId = decoder.pairId();
        into.minSpreadTicks = decoder.minSpreadTicks();
        into.maxSpreadTicks = decoder.maxSpreadTicks();
        into.skewTicks = decoder.skewTicks();
        into.intervalMicros = decoder.intervalMicros();
        into.breakoutMilliBps = decoder.breakoutMilliBps();
        into.breakoutFloorMicros = decoder.breakoutFloorMicros();
        into.tierId = decoder.tierId();
        into.enabled = decoder.enabled() == 1;
        for (int band = 0; band < into.markupTicks.length; band++) {
            into.markupTicks[band] = decoder.markupTicks(band);
        }
        return DecodeResult.OK;
    }
}
