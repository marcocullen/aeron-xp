package org.starquake.feed;

import io.aeron.Publication;
import io.aeron.Subscription;
import io.aeron.logbuffer.BufferClaim;
import io.aeron.logbuffer.FragmentHandler;
import io.aeron.logbuffer.Header;
import org.agrona.DirectBuffer;
import org.agrona.concurrent.Agent;
import org.agrona.concurrent.NanoClock;
import org.starquake.codec.LadderQuote;
import org.starquake.codec.VendorQuoteCodec;
import org.starquake.observe.FeedObserver;
import org.starquake.refdata.LpRegistry;
import org.starquake.refdata.PairRegistry;
import org.starquake.vendor.sbe.GroupSizeEncodingDecoder;
import org.starquake.vendor.sbe.MessageHeaderDecoder;
import org.starquake.vendor.sbe.VendorTickDecoder;

/**
 * Reads the vendor stream, translates each tick, checks it and publishes it in our format.
 *
 * <p>A tick we cannot use still tells us that the source's last price is dead. So if we know the source, a withdrawal is
 * published in its place: a quote with no levels.
 *
 * <p>It never waits for a consumer. A quote the publication will not take is kept until it can be sent or a newer one
 * from the same source replaces it. It cannot just be dropped: for a quiet pair there may be no newer one for a long time.
 *
 * <p>Every message says which feed and vendor session it came from, when its tick was read and when it was sent. The send
 * time less the receive time is all the time the quote spent here, including any wait to be sent.
 */
public final class FeedHandlerAgent implements Agent, FragmentHandler {
    /** The wire field is a uint16, and SBE keeps its highest value for "no value". */
    public static final int MAX_FEED_ID = 65_534;

    private static final int FRAGMENT_LIMIT = 10;
    private static final int RESEND_LIMIT = 10;
    private static final long NO_SEQUENCE_YET = -1;

    private final Subscription subscription;
    private final Publication publication;
    private final VendorMapper mapper;
    private final UnsentQuotes unsent;
    private final int idsPerPair;
    private final NanoClock clock;
    private final FeedCounters counters;
    private final FeedObserver observer;
    /** Without an observer, the clock is not read between the stages. */
    private final boolean observed;

    private final MessageHeaderDecoder header = new MessageHeaderDecoder();
    private final VendorTickDecoder tick = new VendorTickDecoder();
    private final GroupSizeEncodingDecoder bandsHeader = new GroupSizeEncodingDecoder();
    private final LadderQuote quote = new LadderQuote();
    private final VendorQuoteCodec codec = new VendorQuoteCodec();
    private final BufferClaim claim = new BufferClaim();

    private long expectedSequence = NO_SEQUENCE_YET;
    private long sentCount;

    /** Not observed. */
    public FeedHandlerAgent(int feedId, Subscription subscription, Publication publication, PairRegistry pairs,
                            LpRegistry lps, NanoClock clock, FeedCounters counters) {
        this(feedId, subscription, publication, pairs, lps, clock, counters, FeedObserver.NONE);
    }

    /** @param feedId from 1 to {@link #MAX_FEED_ID}, and different for every feed handler */
    public FeedHandlerAgent(int feedId, Subscription subscription, Publication publication, PairRegistry pairs,
                            LpRegistry lps, NanoClock clock, FeedCounters counters, FeedObserver observer) {
        if (feedId < 1 || feedId > MAX_FEED_ID) {
            throw new IllegalArgumentException("feed id out of range: " + feedId);
        }
        quote.feedId = feedId;
        this.subscription = subscription;
        this.publication = publication;
        this.mapper = new VendorMapper(pairs, lps);
        this.idsPerPair = lps.maxLpId() + 1;
        int sourceCount = (pairs.maxPairId() + 1) * idsPerPair;
        this.unsent = new UnsentQuotes(sourceCount);
        this.clock = clock;
        this.counters = counters;
        this.observer = observer;
        this.observed = observer != FeedObserver.NONE;
    }

    @Override
    public int doWork() {
        // A vendor tick is far smaller than the MTU, so it is never fragmented and needs no FragmentAssembler.
        return subscription.poll(this, FRAGMENT_LIMIT) + resend();
    }

    @Override
    public void onFragment(DirectBuffer buffer, int offset, int length, Header aeronHeader) {
        long receiveTimeNanos = clock.nanoTime();
        counters.received.incrementOrdered();
        if (!isCompleteTick(buffer, offset, length)) {
            counters.malformed.incrementOrdered();
            return;
        }
        tick.wrapAndApplyHeader(buffer, offset, header);

        // Before mapping: a tick we reject still arrived, so it is not a gap.
        trackSequence(tick.sequence());

        quote.receiveTimeNanos = receiveTimeNanos;
        // Our vendor's messages carry no session of their own. Aeron gives each connection of the vendor a new one.
        quote.vendorSession = aeronHeader.sessionId();
        MapResult mapped = mapper.map(tick, quote);
        if (mapped != MapResult.OK) {
            count(mapped);
            if (mapped.sourceKnown) {
                // The mapper left it without levels, so this is a withdrawal.
                publish();
            }
            return;
        }
        long mappedNanos = observed ? clock.nanoTime() : 0;
        CleanseResult cleansed = QuoteCleanser.check(quote);
        if (cleansed != CleanseResult.OK) {
            count(cleansed);
            quote.levelCount = 0;
            publish();
            return;
        }
        long cleansedNanos = observed ? clock.nanoTime() : 0;
        if (publish() && observed) {
            observer.onQuoteSent(quote.sourceTimeNanos, receiveTimeNanos, mappedNanos, cleansedNanos, clock.nanoTime());
        }
    }

    private void count(MapResult reject) {
        switch (reject) {
            case OK -> { }
            case UNKNOWN_SYMBOL -> counters.unknownSymbol.incrementOrdered();
            case UNKNOWN_LP -> counters.unknownLp.incrementOrdered();
            case PRICE_OUT_OF_RANGE -> counters.priceOutOfRange.incrementOrdered();
            case TOO_MANY_BANDS -> counters.tooManyBands.incrementOrdered();
        }
    }

    private void count(CleanseResult reject) {
        switch (reject) {
            case OK -> { }
            case BAD_SIZE -> counters.badSize.incrementOrdered();
            case BAD_PRICE -> counters.badPrice.incrementOrdered();
            case CROSSED -> counters.crossed.incrementOrdered();
        }
    }

    /** One number per pair and LP, to index state that is kept for each. */
    private int source(LadderQuote quote) {
        return quote.pairId * idsPerPair + quote.lpId;
    }

    private boolean isCompleteTick(DirectBuffer buffer, int offset, int length) {
        if (length < MessageHeaderDecoder.ENCODED_LENGTH) {
            return false;
        }
        header.wrap(buffer, offset);
        if (header.schemaId() != VendorTickDecoder.SCHEMA_ID || header.templateId() != VendorTickDecoder.TEMPLATE_ID) {
            return false;
        }
        int blockLength = header.blockLength();
        int groupStart = MessageHeaderDecoder.ENCODED_LENGTH + blockLength;
        int entriesStart = groupStart + GroupSizeEncodingDecoder.ENCODED_LENGTH;
        if (blockLength < VendorTickDecoder.BLOCK_LENGTH || length < entriesStart) {
            return false;
        }
        bandsHeader.wrap(buffer, offset + groupStart);
        int bandLength = bandsHeader.blockLength();
        return bandLength >= VendorTickDecoder.BandsDecoder.sbeBlockLength()
                && length >= entriesStart + (long) bandsHeader.numInGroup() * bandLength;
    }

    private void trackSequence(long sequence) {
        if (expectedSequence != NO_SEQUENCE_YET) {
            if (sequence > expectedSequence) {
                counters.ticksMissed.getAndAddOrdered(sequence - expectedSequence);
            } else if (sequence < expectedSequence) {
                counters.sequenceResets.incrementOrdered();
            }
        }
        expectedSequence = sequence + 1;
    }

    /** @return false if it could not be sent now and has to wait */
    private boolean publish() {
        int source = source(quote);
        long result = trySend(quote);
        if (result > 0) {
            unsent.remove(source);
            return true;
        }
        unsent.put(source, quote);
        if (result == Publication.BACK_PRESSURED || result == Publication.ADMIN_ACTION) {
            counters.backPressured.incrementOrdered();
        } else {
            counters.notConnected.incrementOrdered();
        }
        return false;
    }

    private int resend() {
        int sent = 0;
        while (sent < RESEND_LIMIT && !unsent.isEmpty()) {
            int source = unsent.next();
            if (trySend(unsent.get(source)) <= 0) {
                break;
            }
            unsent.remove(source);
            sent++;
        }
        return sent;
    }

    private long trySend(LadderQuote toSend) {
        int length = VendorQuoteCodec.encodedLength(toSend.levelCount);
        long result = publication.tryClaim(length, claim);
        if (result == Publication.ADMIN_ACTION) {
            result = publication.tryClaim(length, claim);
        }
        if (result > 0) {
            // Only now is it certain to go out, so a refused send leaves no hole in the sequence.
            toSend.streamSequence = ++sentCount;
            toSend.sendTimeNanos = clock.nanoTime();
            // Encode straight into the log: no intermediate buffer and no copy.
            codec.encode(toSend, claim.buffer(), claim.offset());
            claim.commit();
            (toSend.levelCount > 0 ? counters.published : counters.withdrawalsPublished).incrementOrdered();
        }
        return result;
    }

    @Override
    public String roleName() {
        return "feed-handler";
    }
}
