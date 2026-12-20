package org.starquake.rfq;

import io.aeron.Image;
import io.aeron.logbuffer.FragmentHandler;
import io.aeron.logbuffer.Header;
import org.agrona.DirectBuffer;
import org.agrona.concurrent.NanoClock;
import org.starquake.codec.ClientQuote;
import org.starquake.codec.ClientQuoteCodec;
import org.starquake.codec.DecodeResult;
import org.starquake.observe.RfqObserver;
import org.starquake.refdata.ClientTier;
import org.starquake.refdata.PairRegistry;

import java.util.ArrayList;
import java.util.List;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;

/**
 * Keeps the board up to date with what the engines send to each tier. All but {@link #onImage} is for the service thread.
 *
 * <p>An engine is known by its image, one for each tier. When an engine is replaced, the old one's last quotes may still
 * wait in its image while the new one already sends. So each price has an owner, and a quote from an engine that came
 * before the owner is not kept. Otherwise the old engine would take the price back, and losing it then would remove the
 * new one's.
 */
final class QuoteReader {
    /** Per image and round, so that they take turns. */
    static final int FRAGMENT_LIMIT = 32;
    /** Rounds in one call. An answer should use the newest quotes, but quotes without end must not hold up the requests. */
    static final int MAX_ROUNDS = 8;

    private final PriceBoard board;
    private final int maxPairId;
    private final boolean clocksCompare;
    private final NanoClock clock;
    private final RfqObserver observer;
    private final RfqCounters counters;

    private final Queue<Engine> arrived = new ConcurrentLinkedQueue<>();
    private final List<Engine> engines = new ArrayList<>();
    /** Who sent the price that the board has, by tier and pair. */
    private final Engine[] owners;
    private final ClientQuoteCodec codec = new ClientQuoteCodec();
    private final ClientQuote quote = new ClientQuote();
    private final FragmentHandler onQuote = this::onQuote;
    /** Whose image is being read. */
    private Engine current;
    private int arrivals;

    QuoteReader(PriceBoard board, PairRegistry pairs, boolean clocksCompare, NanoClock clock, RfqObserver observer,
                RfqCounters counters) {
        this.board = board;
        this.maxPairId = pairs.maxPairId();
        this.clocksCompare = clocksCompare;
        this.clock = clock;
        this.observer = observer;
        this.counters = counters;
        owners = new Engine[ClientTier.COUNT * (maxPairId + 1)];
    }

    /**
     * Called by Aeron, on its own thread or on ours: to ask for an answer stream runs Aeron's client for a moment, and that
     * may be in the middle of looking after the sessions. So it may only hand the image over.
     */
    void onImage(int tierId, Image image) {
        arrived.add(new Engine(tierId, image));
    }

    /**
     * Reads until there is nothing left, or the bound is reached. As in the engine: one round that finds nothing may have
     * met the padding at the end of a term, two in a row mean that nothing is left.
     *
     * @return how many quotes were read
     */
    int poll() {
        for (Engine engine = arrived.poll(); engine != null; engine = arrived.poll()) {
            engine.arrival = ++arrivals;
            engines.add(engine);
        }
        // Aeron closes an image before it lets go of it, and nothing can be read from it after that. So there is no need
        // to be told: we see it here, and no later quote can undo what we do about it.
        for (int i = engines.size() - 1; i >= 0; i--) {
            if (engines.get(i).image.isClosed()) {
                onLost(engines.remove(i));
            }
        }
        int total = 0;
        int emptyRounds = 0;
        for (int round = 0; round < MAX_ROUNDS && emptyRounds < 2; round++) {
            int read = 0;
            for (int i = 0; i < engines.size(); i++) {
                current = engines.get(i);
                read += current.image.poll(onQuote, FRAGMENT_LIMIT);
            }
            emptyRounds = read == 0 ? emptyRounds + 1 : 0;
            total += read;
        }
        if (emptyRounds == 0) {
            counters.quoteBoundReached.incrementOrdered();
        }
        return total;
    }

    private void onLost(Engine engine) {
        counters.enginesLost.incrementOrdered();
        board.onPublisherLost(engine.tierId, engine.image.sessionId());
        for (int i = 0; i < owners.length; i++) {
            if (owners[i] == engine) {
                owners[i] = null;
            }
        }
    }

    private void onQuote(DirectBuffer buffer, int offset, int length, Header header) {
        counters.quotesReceived.incrementOrdered();
        if (codec.decode(buffer, offset, length, quote) != DecodeResult.OK) {
            counters.quotesMalformed.incrementOrdered();
            return;
        }
        countMissed();
        boolean isKnownPair = quote.pairId >= 1 && quote.pairId <= maxPairId;
        int cell = isKnownPair ? current.tierId * (maxPairId + 1) + quote.pairId : 0;
        Engine owner = owners[cell];
        if (owner != null && owner.arrival > current.arrival) {
            counters.quotesSuperseded.incrementOrdered();
            return;
        }
        long now = clock.nanoTime();
        if (!isKnownPair || !board.onQuote(current.tierId, current.image.sessionId(), quote, now)) {
            counters.quotesRefused.incrementOrdered();
            return;
        }
        owners[cell] = current;
        counters.quotesKept.incrementOrdered();
        if (clocksCompare) {
            observer.onPriceStored(quote.sendTimeNanos, now);
        }
    }

    private void countMissed() {
        long expected = current.lastSequence + 1;
        if (current.lastSequence != 0 && quote.sequence > expected) {
            counters.quotesMissed.getAndAddOrdered(quote.sequence - expected);
        }
        current.lastSequence = quote.sequence;
    }

    /** One run of an engine, as one tier hears it. */
    private static final class Engine {
        private final int tierId;
        private final Image image;
        /** Higher is newer. */
        private int arrival;
        /** 0 until the first quote: what came before we joined is not missed. */
        private long lastSequence;

        private Engine(int tierId, Image image) {
            this.tierId = tierId;
            this.image = image;
        }
    }
}
