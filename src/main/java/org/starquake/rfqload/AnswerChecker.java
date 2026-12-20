package org.starquake.rfqload;

import io.aeron.Aeron;
import io.aeron.Subscription;
import io.aeron.logbuffer.FragmentHandler;
import org.agrona.DirectBuffer;
import org.agrona.collections.Int2ObjectHashMap;
import org.agrona.collections.IntHashSet;
import org.agrona.concurrent.UnsafeBuffer;
import org.starquake.codec.ClientQuote;
import org.starquake.codec.ClientQuoteCodec;
import org.starquake.codec.DecodeResult;
import org.starquake.config.ClientListState;
import org.starquake.config.ClientListStateCodec;
import org.starquake.config.ClientRecord;
import org.starquake.config.ClientRecordCodec;
import org.starquake.config.ClientStreams;
import org.starquake.config.Overlay;
import org.starquake.refdata.ClientTier;
import org.starquake.refdata.PairRegistry;
import org.starquake.rfq.RfqAnswer;
import org.starquake.rfq.RfqAnswerCodec;
import org.starquake.rfq.RfqRequest;
import org.starquake.runtime.Channels;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

/**
 * Checks prices against the sources: every match must be the tier's quote with the sequence that the answer names, plus
 * the overlay in the client's record of the revision that the answer names. So a price made of half an old and half a
 * new record is wrong.
 *
 * <p>It hears the quotes and the records itself, and does its own arithmetic, slowly and in the open. The service's own
 * {@code QuoteMatcher} is not used on purpose: a mistake in it would then be in both. It does not check whether a
 * better match was left out.
 *
 * <p>It costs time on the simulator's thread, for every quote and record and for each answer checked. So it is
 * optional, and it checks a sample. It allocates for each new record, which is rare.
 */
final class AnswerChecker {
    /** What became of the matches looked at in one phase. */
    static final class Result {
        /** Whether prices were to be checked at all. */
        boolean wanted;
        long right;
        long wrong;
        /** The first wrong ones, for people. */
        final List<String> examples = new ArrayList<>();

        // Not checked, because we cannot know.
        /** We never heard the quote it names: lost on its way to us, or sent before we listened. */
        long unknownQuote;
        /** We hold another quote of that number, but this tier had several engines, and each counts from 1. */
        long unknownEngine;
        /** We never heard that revision of the client's record. */
        long unknownRecord;
        /** Answers that were due to be checked while too many were waiting already. */
        long skipped;

        /** Right, but a newer quote of that pair had been sent long before the service began on the request. */
        long outdated;

        long checked() {
            return right + wrong;
        }

        long notChecked() {
            return unknownQuote + unknownEngine + unknownRecord + skipped;
        }

        String toJson() {
            return "{\"wanted\":" + wanted + ",\"right\":" + right + ",\"wrong\":" + wrong + ",\"unknownQuote\":"
                    + unknownQuote + ",\"unknownEngine\":" + unknownEngine + ",\"unknownRecord\":" + unknownRecord
                    + ",\"skipped\":" + skipped + ",\"outdated\":" + outdated + "}";
        }

        /** For people. */
        String summary() {
            return !wanted ? "prices not checked" : "prices: " + right + " right, " + wrong + " wrong, " + outdated
                    + " outdated, not checked: " + unknownQuote + " quote not heard, " + unknownEngine
                    + " several engines, " + unknownRecord + " record not heard, " + skipped + " skipped";
        }
    }

    /** An answer may overtake the quote and the record it was made from, on their way to us. So wait before looking. */
    static final long WAIT_NANOS = TimeUnit.MILLISECONDS.toNanos(300);
    /** A newer quote that was sent this long before the service began should have been used. */
    static final long OUTDATED_NANOS = TimeUnit.MILLISECONDS.toNanos(100);
    private static final int MAX_WAITING = 4_096;
    /** For each tier. An answer names a quote of at most 2.5 s ago. A power of two. */
    private static final int QUOTES_KEPT = 1 << 15;
    private static final int RECORDS_KEPT = 16;
    private static final int MAX_EXAMPLES = 5;
    private static final int FRAGMENT_LIMIT = 50;

    private final PairRegistry pairs = PairRegistry.DEFAULT;
    private final int oneIn;
    private final boolean hearsQuotes;
    private final List<Subscription> subscriptions = new ArrayList<>();
    private final List<FragmentHandler> handlers = new ArrayList<>();

    private final ClientQuoteCodec quoteCodec = new ClientQuoteCodec();
    private final ClientRecordCodec recordCodec = new ClientRecordCodec();
    private final ClientListStateCodec stateCodec = new ClientListStateCodec();
    private final RfqAnswerCodec answerCodec = new RfqAnswerCodec();

    /** By tier, then by sequence, so the newest replace the oldest. */
    private final ClientQuote[][] quotes = new ClientQuote[ClientTier.COUNT][QUOTES_KEPT];
    /** By tier, every engine that has sent a quote, by its stream's session. */
    private final IntHashSet[] engines = new IntHashSet[ClientTier.COUNT];
    private ClientQuote nextQuote = new ClientQuote();
    /** By client, the newest last. */
    private final Int2ObjectHashMap<ArrayDeque<ClientRecord>> records = new Int2ObjectHashMap<>();
    private ClientRecord nextRecord = new ClientRecord();
    private final ClientListState state = new ClientListState();

    private final Sample[] waiting = new Sample[MAX_WAITING];
    private long added;
    private long checked;
    private long seen;
    private final RfqAnswer answer = new RfqAnswer();
    private Result result = new Result();

    /**
     * @param quotesFrom  the engine's channel, or null to know the clients' tiers and check nothing
     * @param clientsFrom the control service's channel
     * @param oneIn       check one in so many answers
     */
    AnswerChecker(Aeron aeron, String quotesFrom, String clientsFrom, int oneIn) {
        this.oneIn = oneIn;
        hearsQuotes = quotesFrom != null;
        subscribe(aeron.addSubscription(clientsFrom, ClientStreams.RECORDS_STREAM_ID),
                (buffer, offset, length, header) -> onClient(buffer, offset, length));
        if (hearsQuotes) {
            String channel = Channels.onOneSocket(aeron, quotesFrom);
            for (int tierId = ClientTier.PLATINUM.id; tierId < ClientTier.COUNT; tierId++) {
                int tier = tierId;
                subscribe(aeron.addSubscription(channel, ClientTier.of(tier).streamId),
                        (buffer, offset, length, header) -> onQuote(tier, header.sessionId(), buffer, offset, length));
                engines[tier] = new IntHashSet();
            }
        }
        for (int i = 0; i < MAX_WAITING; i++) {
            waiting[i] = new Sample();
        }
    }

    /** @return the tier's id, or 0 if the client is not known */
    int tierOf(int clientId) {
        ArrayDeque<ClientRecord> known = records.get(clientId);
        return known == null ? 0 : known.peekLast().tierId;
    }

    /** Whether it has heard all clients, and is connected to every stream it needs. */
    boolean isReady() {
        return state.clientCount > 0 && records.size() >= state.clientCount
                && subscriptions.stream().allMatch(Subscription::isConnected);
    }

    /** From now on, count here. */
    void countIn(Result newResult) {
        result = newResult;
        result.wanted = hearsQuotes;
    }

    boolean hasWaiting() {
        return checked < added;
    }

    int doWork(long now) {
        int work = 0;
        for (int i = 0; i < subscriptions.size(); i++) {
            work += subscriptions.get(i).poll(handlers.get(i), FRAGMENT_LIMIT);
        }
        if (checked < added && now - sample(checked).receivedNanos >= WAIT_NANOS) {
            Sample sample = sample(checked++);
            answerCodec.decode(sample.answer, 0, sample.answerLength, answer);
            check(sample.amount, answer);
            work++;
        }
        return work;
    }

    /** Takes one in so many of them, to check later. */
    void onAnswer(RfqRequest request, RfqAnswer quoted, long receivedNanos) {
        if (!hearsQuotes || ++seen % oneIn != 0) {
            return;
        }
        if (added - checked == MAX_WAITING) {
            result.skipped++;
            return;
        }
        Sample sample = sample(added++);
        sample.receivedNanos = receivedNanos;
        sample.amount = request.amount;
        sample.answerLength = answerCodec.encode(quoted, sample.answer, 0);
    }

    private Sample sample(long number) {
        return waiting[(int) number & MAX_WAITING - 1];
    }

    private void check(long amount, RfqAnswer answer) {
        ClientRecord record = recordOf(answer.clientId, answer.clientRevision);
        for (int match = 0; match < answer.matchCount; match++) {
            if (record == null) {
                result.unknownRecord++;
                continue;
            }
            ClientQuote quote = quoteOf(record.tierId, answer.quoteSequences[match]);
            boolean isThatQuote = quote != null && (answer.quoteSendTimeNanos[match] == RfqAnswer.UNKNOWN_TIME
                    || answer.quoteSendTimeNanos[match] == quote.sendTimeNanos);
            String problem;
            if (isThatQuote) {
                problem = problemWith(amount, answer, match, record, quote);
            } else {
                problem = whereItIsFrom(answer, match, record.tierId);
                if (problem == null && quote != null && engines[record.tierId].size() == 1) {
                    problem = "the only engine of that tier sent that quote at another time";
                }
                if (problem == null) {
                    if (quote == null) {
                        result.unknownQuote++;
                    } else {
                        result.unknownEngine++;
                    }
                    continue;
                }
            }
            if (problem != null) {
                result.wrong++;
                if (result.examples.size() < MAX_EXAMPLES) {
                    result.examples.add("client " + answer.clientId + " revision " + answer.clientRevision + " pair "
                            + answer.pairIds[match] + " size " + answer.volumes[match] + " quote "
                            + answer.quoteSequences[match] + ": " + problem);
                }
                continue;
            }
            result.right++;
            if (isOutdated(record.tierId, quote, answer)) {
                result.outdated++;
            }
        }
    }

    /**
     * The quote that the answer names is not the one we have under that number. The time it was sent tells which one it
     * is: no two quotes of a pair are sent at the same time. It looks through all we have, which is slow, but rarely
     * needed.
     *
     * @return what is wrong, or null if we have no such quote
     */
    private String whereItIsFrom(RfqAnswer answer, int match, int clientTierId) {
        long sent = answer.quoteSendTimeNanos[match];
        if (sent == RfqAnswer.UNKNOWN_TIME) {
            return null;
        }
        for (int tierId = ClientTier.PLATINUM.id; tierId < ClientTier.COUNT; tierId++) {
            for (ClientQuote quote : quotes[tierId]) {
                if (quote != null && quote.sendTimeNanos == sent && quote.pairId == answer.pairIds[match]) {
                    return tierId == clientTierId ? "that is quote " + quote.sequence
                            : "that is a price for " + ClientTier.of(tierId).label + ", and the client is "
                            + ClientTier.of(clientTierId).label;
                }
            }
        }
        return null;
    }

    private String problemWith(long amount, RfqAnswer answer, int match, ClientRecord record, ClientQuote quote) {
        int pairId = answer.pairIds[match];
        if (quote.pairId != pairId) {
            return "that quote is for pair " + quote.pairId;
        }
        Overlay overlay = record.overlay(pairId);
        if (!overlay.enabled) {
            return "the client is switched off";
        }
        if (amount > overlay.maxAmount) {
            return amount + " is more than the client may ask for";
        }
        if (quote.configRevision != answer.configRevisions[match]) {
            return "the quote has configuration revision " + quote.configRevision;
        }
        for (int band = 0; band < quote.bandCount; band++) {
            if (quote.volumes[band] == answer.volumes[match]) {
                long tick = pairs.tickUnits(pairId);
                long bid = bid(quote.bids[band], quote.asks[band], overlay, tick);
                long ask = ask(quote.bids[band], quote.asks[band], overlay, tick);
                return bid == answer.bids[match] && ask == answer.asks[match] ? null
                        : answer.bids[match] + "/" + answer.asks[match] + " and not " + bid + "/" + ask;
            }
        }
        return "the quote has no such size";
    }

    /** docs/RFQ.md, "Overlays", one step after the other. */
    static long bid(long tierBid, long tierAsk, Overlay overlay, long tick) {
        long bid = tierBid - overlay.markupTicks * tick + overlay.skewTicks * tick;
        long ask = tierAsk + overlay.markupTicks * tick + overlay.skewTicks * tick;
        long missing = overlay.minSpreadTicks * tick - (ask - bid);
        if (missing <= 0) {
            return bid;
        }
        // Half of what is missing on each side. Twice the bid, so that the half is exact. Then down to a whole tick.
        long twice = 2 * bid - missing;
        return (twice - Math.floorMod(twice, 2 * tick)) / 2;
    }

    static long ask(long tierBid, long tierAsk, Overlay overlay, long tick) {
        long bid = tierBid - overlay.markupTicks * tick + overlay.skewTicks * tick;
        long ask = tierAsk + overlay.markupTicks * tick + overlay.skewTicks * tick;
        long missing = overlay.minSpreadTicks * tick - (ask - bid);
        if (missing <= 0) {
            return ask;
        }
        // And up to a whole tick.
        long twice = 2 * ask + missing;
        return (twice + Math.floorMod(-twice, 2 * tick)) / 2;
    }

    private boolean isOutdated(int tierId, ClientQuote used, RfqAnswer answer) {
        long sequence = used.sequence + 1;
        for (ClientQuote later = quoteOf(tierId, sequence); later != null; later = quoteOf(tierId, ++sequence)) {
            if (answer.startTimeNanos - later.sendTimeNanos < OUTDATED_NANOS) {
                return false;
            }
            if (later.pairId == used.pairId) {
                return true;
            }
        }
        return false;
    }

    private ClientQuote quoteOf(int tierId, long sequence) {
        ClientQuote quote = quotes[tierId][(int) sequence & QUOTES_KEPT - 1];
        return quote != null && quote.sequence == sequence ? quote : null;
    }

    private ClientRecord recordOf(int clientId, long revision) {
        ArrayDeque<ClientRecord> known = records.get(clientId);
        if (known != null) {
            for (ClientRecord record : known) {
                if (record.revision == revision) {
                    return record;
                }
            }
        }
        return null;
    }

    private void onQuote(int tierId, int engine, DirectBuffer buffer, int offset, int length) {
        if (quoteCodec.decode(buffer, offset, length, nextQuote) != DecodeResult.OK) {
            return;
        }
        engines[tierId].add(engine);
        int at = (int) nextQuote.sequence & QUOTES_KEPT - 1;
        ClientQuote old = quotes[tierId][at];
        quotes[tierId][at] = nextQuote;
        nextQuote = old == null ? new ClientQuote() : old;
    }

    private void onClient(DirectBuffer buffer, int offset, int length) {
        if (recordCodec.decode(buffer, offset, length, nextRecord) != DecodeResult.OK) {
            stateCodec.decode(buffer, offset, length, state);
            return;
        }
        if (recordOf(nextRecord.clientId, nextRecord.revision) != null) {
            return;
        }
        ArrayDeque<ClientRecord> known = records.get(nextRecord.clientId);
        if (known == null) {
            known = new ArrayDeque<>(1);
            records.put(nextRecord.clientId, known);
        }
        if (!known.isEmpty() && known.peekLast().revision > nextRecord.revision) {
            return;
        }
        known.addLast(nextRecord);
        nextRecord = known.size() > RECORDS_KEPT ? known.removeFirst() : new ClientRecord();
    }

    private void subscribe(Subscription subscription, FragmentHandler handler) {
        subscriptions.add(subscription);
        handlers.add(handler);
    }

    /** An answer that waits to be checked. */
    private static final class Sample {
        private final UnsafeBuffer answer = new UnsafeBuffer(new byte[RfqAnswerCodec.MAX_ENCODED_LENGTH]);
        private int answerLength;
        private long receivedNanos;
        private long amount;
    }
}
