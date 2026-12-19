package org.starquake.client;

import io.aeron.Subscription;
import io.aeron.logbuffer.FragmentHandler;
import io.aeron.logbuffer.Header;
import org.agrona.DirectBuffer;
import org.agrona.concurrent.Agent;
import org.agrona.concurrent.NanoClock;
import org.starquake.codec.ClientQuote;
import org.starquake.codec.ClientQuoteCodec;
import org.starquake.codec.DecodeResult;

import java.math.BigDecimal;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.TimeUnit;

/**
 * Reads client quotes, and once a second prints how many came and the latest price of each pair. It does both on one
 * thread and builds strings as it likes: it is not on our latency path.
 */
final class ClientSimAgent implements Agent, FragmentHandler {
    private static final int FRAGMENT_LIMIT = 10;
    private static final long REPORT_INTERVAL_NANOS = TimeUnit.SECONDS.toNanos(1);

    private final Subscription subscription;
    private final NanoClock clock;
    private final ClientQuoteCodec codec = new ClientQuoteCodec();
    private final Map<Integer, Pair> pairs = new TreeMap<>();
    private final ClientQuote quote = new ClientQuote();
    private long received;
    private long malformed;
    private long nextReport;

    ClientSimAgent(Subscription subscription, NanoClock clock) {
        this.subscription = subscription;
        this.clock = clock;
        nextReport = clock.nanoTime() + REPORT_INTERVAL_NANOS;
    }

    @Override
    public int doWork() {
        long now = clock.nanoTime();
        if (now - nextReport >= 0) {
            System.out.println(this);
            nextReport = now + REPORT_INTERVAL_NANOS;
        }
        return subscription.poll(this, FRAGMENT_LIMIT);
    }

    @Override
    public void onFragment(DirectBuffer buffer, int offset, int length, Header header) {
        received++;
        if (codec.decode(buffer, offset, length, quote) != DecodeResult.OK) {
            malformed++;
            return;
        }
        Pair pair = pairs.computeIfAbsent(quote.pairId, id -> new Pair());
        pair.count++;
        pair.hasPrice = quote.bandCount > 0;
        pair.volume = quote.volumes[0];
        pair.bid = quote.bids[0];
        pair.ask = quote.asks[0];
    }

    /** The totals, then each pair as id, count and the price of the smallest size on offer. */
    @Override
    public String toString() {
        StringBuilder text = new StringBuilder("received=" + received + " malformed=" + malformed);
        pairs.forEach((id, pair) -> text.append(" | pair ").append(id).append(": ").append(pair));
        return text.toString();
    }

    @Override
    public String roleName() {
        return "client-sim";
    }

    private static final class Pair {
        private long count;
        private boolean hasPrice;
        private long volume;
        private long bid;
        private long ask;

        @Override
        public String toString() {
            return count + " quotes, "
                    + (hasPrice ? price(bid) + "/" + price(ask) + " for " + volume : "no price");
        }

        private static String price(long units) {
            return BigDecimal.valueOf(units, 8).toPlainString();
        }
    }
}
