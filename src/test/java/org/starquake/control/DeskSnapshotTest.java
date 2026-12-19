package org.starquake.control;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.starquake.codec.ClientQuote;
import org.starquake.codec.SendReason;
import org.starquake.config.TierConfig;
import org.starquake.refdata.ClientTier;
import org.starquake.refdata.PairRegistry;
import org.starquake.refdata.StandardBands;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

class DeskSnapshotTest {
    private static final Path SAMPLE = Path.of("dashboard/sample-desk.json");
    private static final long NOW = TimeUnit.SECONDS.toNanos(2);

    /** What the sample shows is played back as settings and quotes, and must give the sample again, to the letter. */
    @Test
    void makesExactlyTheSample() throws IOException {
        JsonNode sample = new ObjectMapper().readTree(Files.readString(SAMPLE));
        List<String> symbols = new ArrayList<>();
        sample.get("pairs").forEach(pair -> symbols.add(pair.get("symbol").textValue()));
        TierConfig[] configs = new TierConfig[symbols.size() * ClientTier.COUNT];
        LiveCell[] live = new LiveCell[configs.length];
        for (JsonNode pair : sample.get("pairs")) {
            int pairId = pair.get("id").intValue();
            LiveCell house = new LiveCell(0);
            live[ConfigStore.index(pairId, 0)] = house;
            if (!pair.get("market").isNull()) {
                house.onQuote(quote(pair.get("market").get("quote"), 1), ago(pair.get("market")));
            }
            for (JsonNode cell : pair.get("tiers")) {
                int index = ConfigStore.index(pairId, cell.get("tier").intValue());
                configs[index] = config(cell.get("config"));
                live[index] = new LiveCell(0);
                // Both rates are over two seconds here, so that 1.5 a second is possible.
                int quotes = (int) (cell.get("quotesPerSecond").doubleValue() * 2);
                int breakouts = (int) (cell.get("breakoutsPerSecond").doubleValue() * 2);
                for (int i = 0; i < quotes; i++) {
                    ClientQuote quote = quote(cell.get("quote"), cell.get("liveRevision").longValue());
                    quote.sendReason = i < breakouts ? SendReason.BREAKOUT.id : SendReason.INTERVAL.id;
                    live[index].onQuote(quote, ago(cell));
                }
            }
        }

        String json = DeskSnapshot.json(new PairRegistry(symbols), configs, live, sample.get("time").longValue(), NOW);

        assertEquals(Files.readString(SAMPLE).replaceAll("\\s", ""), json);
    }

    @Test
    void showsABandWithoutAPriceAsNull() {
        LiveCell cell = new LiveCell(0);
        assertNull(cell.prices());
        assertNull(cell.ageMillis(5));
        ClientQuote quote = new ClientQuote();
        quote.bandCount = 2;
        quote.volumes[0] = StandardBands.volume(1);
        quote.bids[0] = 10;
        quote.asks[0] = 12;
        quote.volumes[1] = 77;
        quote.asks[1] = 13;
        cell.onQuote(quote, 0);
        assertArrayEquals(new long[][]{null, {10, 12}, null, null}, cell.prices());

        quote.bandCount = 0;
        cell.onQuote(quote, 0);
        assertNull(cell.prices(), "told to stop");
        assertEquals(1, cell.ageMillis(1_999_999));
    }

    @Test
    void ratesAreOverTheLastSecond() {
        long quarter = TimeUnit.MILLISECONDS.toNanos(250);
        RateMeter meter = new RateMeter(0);
        assertEquals(0, meter.perSecond(0));
        for (int look = 1; look <= 8; look++) {
            for (int i = 0; i < 5; i++) {
                meter.count();
            }
            assertEquals(Math.min(look, 4) * 5, meter.perSecond(look * quarter));
        }
        assertEquals(15, meter.perSecond(9 * quarter));
        for (int look = 10; look < 12; look++) {
            meter.perSecond(look * quarter);
        }
        assertEquals(0, meter.perSecond(12 * quarter));
        for (int i = 0; i < 100; i++) {
            meter.count();
        }
        assertEquals(40, meter.perSecond(19 * quarter), "this look was 1.5 s late, and covers 2.5 s");
    }

    private static long ago(JsonNode heard) {
        return NOW - TimeUnit.MILLISECONDS.toNanos(heard.get("ageMillis").longValue());
    }

    private static ClientQuote quote(JsonNode prices, long revision) {
        ClientQuote quote = new ClientQuote();
        quote.configRevision = revision;
        for (int band = 0; band < prices.size(); band++) {
            if (!prices.get(band).isNull()) {
                quote.volumes[quote.bandCount] = StandardBands.volume(band);
                quote.bids[quote.bandCount] = prices.get(band).get(0).longValue();
                quote.asks[quote.bandCount++] = prices.get(band).get(1).longValue();
            }
        }
        return quote;
    }

    private static TierConfig config(JsonNode values) {
        TierConfig config = new TierConfig();
        config.revision = values.get("revision").longValue();
        config.enabled = values.get("enabled").booleanValue();
        for (int band = 0; band < config.markupTicks.length; band++) {
            config.markupTicks[band] = values.get("markupTicks").get(band).intValue();
        }
        config.minSpreadTicks = values.get("minSpreadTicks").intValue();
        config.maxSpreadTicks = values.get("maxSpreadTicks").intValue();
        config.skewTicks = values.get("skewTicks").intValue();
        config.intervalMicros = values.get("intervalMicros").intValue();
        config.breakoutMilliBps = values.get("breakoutMilliBps").intValue();
        config.breakoutFloorMicros = values.get("breakoutFloorMicros").intValue();
        config.maxVolume = values.get("maxVolume").longValue();
        return config;
    }
}
