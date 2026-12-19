package org.starquake.config;

import org.agrona.concurrent.UnsafeBuffer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.starquake.codec.DecodeResult;
import org.starquake.config.sbe.MessageHeaderEncoder;

import java.util.Arrays;
import java.util.List;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;

class TierConfigTest {
    private final TierConfigCodec codec = new TierConfigCodec();
    private final UnsafeBuffer buffer = new UnsafeBuffer(new byte[256]);

    @Test
    void roundTripsEveryFieldAtAnOffset() {
        codec.encode(config(), buffer, 8);
        TierConfig received = new TierConfig();

        assertEquals(DecodeResult.OK, codec.decode(buffer, 8, TierConfigCodec.ENCODED_LENGTH, received));
        assertEquals(values(config()), values(received));
        assertEquals(0, buffer.getLong(0), "nothing may be written before the offset");

        TierConfig copy = new TierConfig();
        copy.copyFrom(config());
        assertEquals(values(config()), values(copy));
    }

    @Test
    void rejectsWhatIsNotAWholeConfig() {
        codec.encode(config(), buffer, 0);
        TierConfig untouched = new TierConfig();
        for (int length = 0; length < TierConfigCodec.ENCODED_LENGTH; length++) {
            assertEquals(DecodeResult.TOO_SHORT, codec.decode(buffer, 0, length, untouched));
        }
        new MessageHeaderEncoder().wrap(buffer, 0).schemaId(1);
        assertEquals(DecodeResult.WRONG_SCHEMA, codec.decode(buffer, 0, 256, untouched));
        new MessageHeaderEncoder().wrap(buffer, 0).schemaId(300).templateId(9);
        assertEquals(DecodeResult.WRONG_TEMPLATE, codec.decode(buffer, 0, 256, untouched));
        assertEquals(values(new TierConfig()), values(untouched));
    }

    @ParameterizedTest
    @EnumSource(value = ConfigProblem.class, names = "NONE", mode = EnumSource.Mode.EXCLUDE)
    void findsAValueOutsideItsLimits(ConfigProblem problem) {
        for (Consumer<TierConfig> mistake : mistakes(problem)) {
            TierConfig config = config();
            assertEquals(ConfigProblem.NONE, config.check());
            mistake.accept(config);
            assertEquals(problem, config.check());
        }
    }

    private static List<Consumer<TierConfig>> mistakes(ConfigProblem problem) {
        return switch (problem) {
            case NONE -> List.of();
            case MARKUP -> List.of(c -> c.markupTicks[3] = -1, c -> c.markupTicks[0] = 201);
            case MIN_SPREAD -> List.of(c -> c.minSpreadTicks = -1, c -> c.minSpreadTicks = 5_001);
            case MAX_SPREAD -> List.of(c -> c.maxSpreadTicks = c.minSpreadTicks - 1, c -> c.maxSpreadTicks = 5_001, c -> {
                c.minSpreadTicks = 0;
                c.maxSpreadTicks = 0;
            });
            case SKEW -> List.of(c -> c.skewTicks = -101, c -> c.skewTicks = 101);
            case INTERVAL -> List.of(c -> c.intervalMicros = -1, c -> c.intervalMicros = 60_000_001);
            case BREAKOUT -> List.of(c -> c.breakoutMilliBps = -1, c -> c.breakoutMilliBps = 100_001);
            case BREAKOUT_FLOOR -> List.of(c -> c.breakoutFloorMicros = -1,
                    c -> c.breakoutFloorMicros = c.intervalMicros + 1);
            case MAX_VOLUME -> List.of(c -> c.maxVolume = 999_999, c -> c.maxVolume = 1_000_000_001);
        };
    }

    private static TierConfig config() {
        TierConfig config = new TierConfig();
        config.pairId = 28;
        config.tierId = 4;
        config.revision = 1L << 40;
        config.enabled = true;
        for (int band = 0; band < config.markupTicks.length; band++) {
            config.markupTicks[band] = band + 1;
        }
        config.minSpreadTicks = 5;
        config.maxSpreadTicks = 500;
        config.skewTicks = -7;
        config.intervalMicros = 5_000;
        config.breakoutMilliBps = 50;
        config.breakoutFloorMicros = 1_000;
        config.maxVolume = 25_000_000;
        return config;
    }

    private static List<Object> values(TierConfig config) {
        return List.of(config.pairId, config.tierId, config.revision, config.enabled, Arrays.toString(config.markupTicks),
                config.minSpreadTicks, config.maxSpreadTicks, config.skewTicks, config.intervalMicros,
                config.breakoutMilliBps, config.breakoutFloorMicros, config.maxVolume);
    }
}
