package org.starquake.client;

import io.aeron.Subscription;
import io.aeron.logbuffer.FragmentHandler;
import org.agrona.DirectBuffer;
import org.agrona.concurrent.Agent;
import org.agrona.concurrent.NanoClock;
import org.starquake.codec.ClientQuote;
import org.starquake.codec.ClientQuoteCodec;
import org.starquake.codec.DecodeResult;
import org.starquake.refdata.ClientTier;

import java.math.BigDecimal;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.stream.Collectors;

/**
 * Reads the client quotes of one or more tiers, and once a second prints how many each was sent and its latest price of
 * one pair. It does both on one thread and builds strings as it likes: it is not on our latency path.
 */
final class ClientSimAgent implements Agent {
    /** One tier's stream. */
    record Feed(ClientTier tier, Subscription subscription) {
    }

    private static final int FRAGMENT_LIMIT = 50;
    private static final long REPORT_INTERVAL_NANOS = TimeUnit.SECONDS.toNanos(1);

    private final List<TierView> tiers;
    private final int shownPairId;
    private final String shownSymbol;
    private final NanoClock clock;
    private final Consumer<String> out;
    private final ClientQuoteCodec codec = new ClientQuoteCodec();
    private final ClientQuote quote = new ClientQuote();
    private long malformed;
    private long lastReport;

    /** @param shownPairId the pair whose price is printed */
    ClientSimAgent(List<Feed> feeds, int shownPairId, String shownSymbol, NanoClock clock,
                   Consumer<String> out) {
        this.tiers = feeds.stream().map(TierView::new).toList();
        this.shownPairId = shownPairId;
        this.shownSymbol = shownSymbol;
        this.clock = clock;
        this.out = out;
        lastReport = clock.nanoTime();
    }

    @Override
    public int doWork() {
        long elapsed = clock.nanoTime() - lastReport;
        if (elapsed >= REPORT_INTERVAL_NANOS) {
            out.accept(report(elapsed));
            lastReport += elapsed;
        }
        int read = 0;
        for (TierView tier : tiers) {
            read += tier.feed.subscription.poll(tier.handler, FRAGMENT_LIMIT);
        }
        return read;
    }

    /** One line, and the counting starts again. */
    private String report(long elapsedNanos) {
        String line = tiers.stream().map(tier -> tier.report(elapsedNanos))
                .collect(Collectors.joining(" | ", shownSymbol + ": ", ""));
        return malformed == 0 ? line : line + " | malformed=" + malformed;
    }

    @Override
    public String roleName() {
        return "client-sim";
    }

    private final class TierView {
        private final Feed feed;
        private final FragmentHandler handler = (buffer, offset, length, header) -> onQuote(buffer, offset, length);
        private long count;
        private String price = "nothing yet";

        private TierView(Feed feed) {
            this.feed = feed;
        }

        private void onQuote(DirectBuffer buffer, int offset, int length) {
            if (codec.decode(buffer, offset, length, quote) != DecodeResult.OK) {
                malformed++;
                return;
            }
            count++;
            if (quote.pairId == shownPairId) {
                // The smallest size on offer.
                price = quote.bandCount == 0 ? "no price"
                        : price(quote.bids[0]) + "/" + price(quote.asks[0]) + " for " + quote.volumes[0];
            }
        }

        private String report(long elapsedNanos) {
            long perSecond = Math.round(count * 1e9 / elapsedNanos);
            count = 0;
            return feed.tier.label + " " + perSecond + "/s " + price;
        }

        private static String price(long units) {
            return BigDecimal.valueOf(units, 8).stripTrailingZeros().toPlainString();
        }
    }
}
