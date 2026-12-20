package org.starquake.rfq;

import io.aeron.Aeron;
import io.aeron.ExclusivePublication;
import io.aeron.Publication;
import io.aeron.Subscription;
import io.aeron.exceptions.AeronException;
import io.aeron.logbuffer.BufferClaim;
import io.aeron.logbuffer.FragmentHandler;
import org.agrona.DirectBuffer;
import org.agrona.concurrent.NanoClock;
import org.starquake.codec.DecodeResult;

import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.random.RandomGenerator;

/**
 * One session with every instance of the RFQ service. Streams to and from all of them are open from the start, so
 * moving to another one needs no set-up.
 *
 * <p><b>Which instance.</b> It keeps to one until that one fails: an attempt gets no answer in time, the connection
 * goes, or it says {@link RfqStatus#NOT_READY}. New requests then go to the next one at once. Those in flight wait out
 * their own time, or go at once if the connection is gone, so all of them have reached the other instance within one
 * timeout.
 *
 * <p>An instance that failed is trusted again when it answers in time a request that it was sent <i>after</i> that, or
 * has connected anew. What it still answers of the earlier ones says nothing: one that loses some answers sends the
 * others. If all have failed, it stays where it is, and each second attempt tries another one. So a session moves at
 * most once for each failure, and there is no time to wait before trying again.
 *
 * <p><b>Back-pressure is not a lost request.</b> A burst larger than Aeron's window is kept and sent in order as the
 * window opens. Its time to wait for an answer runs from {@link #ask}, not from then. Only with {@code maxInFlight}
 * requests waiting already does {@code ask} return {@link #NOT_SENT}, as it does with no connection to any instance.
 *
 * <p>Nothing is allocated after the constructor, except when an instance has gone and its streams are opened anew. The
 * listener may call {@link #ask}, but not {@link #doWork}.
 */
public final class AeronRfqClient implements RfqClient {
    public static final int MAX_IN_FLIGHT = 1 << 20;
    public static final long DEFAULT_TIMEOUT_NANOS = TimeUnit.MILLISECONDS.toNanos(250);

    /**
     * Where one instance is.
     *
     * @param requestChannel that it listens at
     * @param answerChannel  with {@code control-mode=response} and its control address
     */
    public record Instance(String requestChannel, String answerChannel) {
    }

    private static final int MAX_ATTEMPTS = 2;
    private static final int FRAGMENT_LIMIT = 64;
    private static final long MAX_CONNECT_NANOS = TimeUnit.SECONDS.toNanos(5);

    private final Link[] links;
    private final NanoClock clock;
    private final long timeoutNanos;
    private final RfqClientCounters counters;
    private final Listener listener;

    private final RfqRequestCodec requestCodec = new RfqRequestCodec();
    private final RfqAnswerCodec answerCodec = new RfqAnswerCodec();
    private final RfqAnswer answer = new RfqAnswer();
    private final BufferClaim claim = new BufferClaim();

    /** A request id is a number that counts attempts, with the index of the slot in its lowest bits. */
    private final Slot[] slots;
    private final int slotBits;
    private long attemptCount;

    // The free ones, the one used longest ago first, so that a slot remembers its last request for as long as possible.
    private Slot firstFree;
    private Slot lastFree;

    private Link current;

    /**
     * Waits for the Media Driver to open the streams, but not for a connection.
     *
     * @param aeron       of a driver from {@link RfqChannels#driverContext}. The caller closes it
     * @param instances   all there are
     * @param random      chooses the one to start with
     * @param maxInFlight rounded up to a power of two
     */
    public AeronRfqClient(Aeron aeron, List<Instance> instances, NanoClock clock, RandomGenerator random,
                          long timeoutNanos, int maxInFlight, RfqClientCounters counters, Listener listener) {
        if (instances.isEmpty() || timeoutNanos <= 0 || maxInFlight < 1 || maxInFlight > MAX_IN_FLIGHT) {
            throw new IllegalArgumentException(
                    "instances=" + instances + " timeoutNanos=" + timeoutNanos + " maxInFlight=" + maxInFlight);
        }
        this.clock = clock;
        this.timeoutNanos = timeoutNanos;
        this.counters = counters;
        this.listener = listener;
        slotBits = maxInFlight == 1 ? 0 : Integer.SIZE - Integer.numberOfLeadingZeros(maxInFlight - 1);
        slots = new Slot[1 << slotBits];
        for (int i = 0; i < slots.length; i++) {
            slots[i] = new Slot(i);
            free(slots[i]);
        }
        links = new Link[instances.size()];
        for (int i = 0; i < links.length; i++) {
            links[i] = new Link(i, aeron, instances.get(i));
        }
        current = links[random.nextInt(links.length)];
    }

    @Override
    public long ask(RfqRequest request) {
        chooseInstance();
        if (!current.isConnected()) {
            counters.notConnected.incrementOrdered();
            return NOT_SENT;
        }
        Slot slot = firstFree;
        if (slot == null) {
            counters.tooManyInFlight.incrementOrdered();
            return NOT_SENT;
        }
        firstFree = slot.next;
        slot.request.copyFrom(request);
        slot.attempts = 0;
        attempt(slot, current);
        slot.ticket = slot.request.requestId;
        counters.asked.incrementOrdered();
        return slot.ticket;
    }

    @Override
    public int doWork() {
        int work = 0;
        long now = clock.nanoTime();
        for (Link link : links) {
            if (!link.isOpen()) {
                link.finishOpening();
                continue;
            }
            work += link.sendWaiting();
            boolean connected = link.isConnected();
            work += link.answers.poll(link.handler, FRAGMENT_LIMIT);
            if (!connected || link.isFirstOverdue(now)) {
                // After a pause of this thread the answer may be here and only wait to be read. Then it is not late.
                work += link.readAllThatIsHere();
                work += giveUp(link, !connected, now);
            }
            link.lookAfterConnection(connected);
        }
        return work;
    }

    /** How many instances can be asked now. */
    public int connectedInstances() {
        int connected = 0;
        for (Link link : links) {
            connected += link.isConnected() ? 1 : 0;
        }
        return connected;
    }

    /** The index of the instance that the next request goes to first, as far as is known now. */
    public int currentInstance() {
        return current.index;
    }

    @Override
    public void close() {
        for (Link link : links) {
            link.close();
        }
    }

    /** Stays with the current instance unless it has failed and another one is better. */
    private void chooseInstance() {
        boolean connected = current.isConnected();
        if (connected && !current.failed) {
            return;
        }
        Link other = otherThan(current);
        if (other != null && (!other.failed || !connected)) {
            current = other;
            counters.moves.incrementOrdered();
        }
    }

    /** The next one that is connected, rather one that has not failed. Null if there is none */
    private Link otherThan(Link link) {
        Link second = null;
        for (int i = 1; i < links.length; i++) {
            Link other = links[(link.index + i) % links.length];
            if (other.isConnected()) {
                if (!other.failed) {
                    return other;
                }
                second = second == null ? other : second;
            }
        }
        return second;
    }

    private void attempt(Slot slot, Link link) {
        slot.attempts++;
        slot.request.requestId = ++attemptCount << slotBits | slot.index;
        slot.askedNanos = clock.nanoTime();
        link.add(slot);
        // If others wait, it goes behind them.
        if (link.firstWaiting != slot || !link.send(slot)) {
            counters.backPressured.incrementOrdered();
        }
    }

    /** On all, or on those that were overdue at that time. They are in the order in which they were asked. */
    private int giveUp(Link link, boolean all, long now) {
        int count = 0;
        while (all ? link.first != null : link.isFirstOverdue(now)) {
            (all ? counters.disconnected : counters.timeouts).incrementOrdered();
            giveUpOnFirst(link);
            count++;
        }
        return count;
    }

    private void giveUpOnFirst(Link link) {
        Slot slot = link.first;
        link.fail();
        link.remove(slot);
        if (!askAgain(slot, link)) {
            free(slot);
            counters.unanswered.incrementOrdered();
            listener.onNoAnswer(slot.ticket, slot.attempts);
        }
    }

    /** @return false if it has had its two attempts, or there is no other instance */
    private boolean askAgain(Slot slot, Link failed) {
        Link other = slot.attempts < MAX_ATTEMPTS ? otherThan(failed) : null;
        if (other == null) {
            return false;
        }
        counters.secondAttempts.incrementOrdered();
        attempt(slot, other);
        return true;
    }

    private void onAnswer(Link link, DirectBuffer buffer, int offset, int length) {
        long received = clock.nanoTime();
        if (answerCodec.decode(buffer, offset, length, answer) != DecodeResult.OK || !RfqStatus.isKnown(answer.status)) {
            counters.malformed.incrementOrdered();
            return;
        }
        long id = answer.requestId;
        if (id <= 0 || id >>> slotBits == 0 || id >>> slotBits > attemptCount) {
            counters.wrong.incrementOrdered();
            return;
        }
        Slot slot = slots[(int) id & slots.length - 1];
        if (id == slot.answeredId) {
            counters.duplicate.incrementOrdered();
            return;
        }
        if (slot.link == null || id != slot.request.requestId) {
            counters.late.incrementOrdered();
            return;
        }
        if (slot.link != link || !slot.sent || answer.clientId != slot.request.clientId) {
            counters.wrong.incrementOrdered();
            return;
        }
        slot.answeredId = id;
        link.remove(slot);
        if (answer.status == RfqStatus.NOT_READY.id) {
            link.fail();
            if (askAgain(slot, link)) {
                return;
            }
        } else if (id >>> slotBits > link.failedAtAttempt) {
            link.failed = false;
        }
        free(slot);
        counters.answered.incrementOrdered();
        listener.onAnswer(slot.ticket, answer, received, received - slot.sentNanos, slot.attempts);
    }

    private void free(Slot slot) {
        slot.next = null;
        if (firstFree == null) {
            firstFree = slot;
        } else {
            lastFree.next = slot;
        }
        lastFree = slot;
    }

    /** Room for one request in flight. */
    private static final class Slot {
        private final int index;
        /** With the id of the latest attempt. */
        private final RfqRequest request = new RfqRequest();
        private long ticket;
        private int attempts;
        /** When the latest attempt began, and when it went out. They differ only under back-pressure. */
        private long askedNanos;
        private long sentNanos;
        private boolean sent;
        /** Of the last attempt in this slot that got an answer. Also after the slot is free. */
        private long answeredId;
        /** Where the latest attempt went. Null if the slot is free. */
        private Link link;
        private Slot previous;
        private Slot next;

        private Slot(int index) {
            this.index = index;
        }
    }

    /** One instance: the streams, and the attempts that wait for its answer, the oldest first. */
    private final class Link {
        private final int index;
        private final Aeron aeron;
        private final Instance instance;
        /** Both null while they are being opened anew. */
        private Subscription answers;
        private ExclusivePublication requests;
        private long answersId;
        private long requestsId;
        private boolean isOpening;
        private long openingSince;
        /** Since when only one direction has been connected. Only if {@link #isHalfConnected}. */
        private long halfConnectedSince;
        private boolean isHalfConnected;
        private final FragmentHandler handler = (buffer, offset, length, header) -> onAnswer(this, buffer, offset, length);
        /** It did not do its job, and has not shown since that it can. */
        private boolean failed;
        /** The number of the last attempt, at any instance, before it failed. */
        private long failedAtAttempt;
        private boolean wasConnected;

        private Slot first;
        private Slot last;
        /** The oldest that has not gone out because of back-pressure. All after it have not either. */
        private Slot firstWaiting;

        private Link(int index, Aeron aeron, Instance instance) {
            this.index = index;
            this.aeron = aeron;
            this.instance = instance;
            // Here it may wait, and a wrong channel is heard of at once.
            answers = aeron.addSubscription(instance.answerChannel(), RfqChannels.ANSWER_STREAM_ID);
            requests = aeron.addExclusivePublication(
                    RfqChannels.requestsAnsweredOn(instance.requestChannel(), answers.registrationId()),
                    RfqChannels.REQUEST_STREAM_ID);
        }

        private void fail() {
            failed = true;
            failedAtAttempt = attemptCount;
        }

        private boolean isFirstOverdue(long now) {
            return first != null && now - first.askedNanos >= timeoutNanos;
        }

        /**
         * Reads on until it has caught up. A poll that brings less than it might has, except that it stops at the end of
         * a term, so it takes two. There is an end to it even if answers come faster than we read them: no more can have
         * been here than there are slots, with one late answer for each.
         */
        private int readAllThatIsHere() {
            int read = 0;
            int caughtUp = 0;
            while (caughtUp < 2 && read < 2 * slots.length) {
                int count = answers.poll(handler, FRAGMENT_LIMIT);
                read += count;
                caughtUp += count < FRAGMENT_LIMIT ? 1 : 0;
            }
            return read;
        }

        private boolean isOpen() {
            return requests != null;
        }

        /** In both directions. Until the service has opened the stream for our answers, it could not answer. */
        private boolean isConnected() {
            return isOpen() && requests.isConnected() && answers.isConnected();
        }

        /**
         * Aeron ties a subscription for answers to one service for good. If that one is started again, requests reach
         * it, but its answers never reach us. So both streams are replaced once a connection is lost, and also when one
         * direction has been missing for longer than it could take to connect.
         */
        private void lookAfterConnection(boolean connected) {
            if (connected) {
                failed &= wasConnected;
                wasConnected = true;
                isHalfConnected = false;
                return;
            }
            boolean half = requests.isConnected() || answers.isConnected();
            long now = clock.nanoTime();
            if (half && !isHalfConnected) {
                halfConnectedSince = now;
            }
            isHalfConnected = half;
            if (wasConnected || half && now - halfConnectedSince >= MAX_CONNECT_NANOS) {
                wasConnected = false;
                isHalfConnected = false;
                close();
                startOpening();
            }
        }

        private void startOpening() {
            isOpening = true;
            openingSince = clock.nanoTime();
            answersId = aeron.asyncAddSubscription(instance.answerChannel(), RfqChannels.ANSWER_STREAM_ID);
            requestsId = aeron.asyncAddExclusivePublication(
                    RfqChannels.requestsAnsweredOn(instance.requestChannel(), answersId), RfqChannels.REQUEST_STREAM_ID);
            counters.reopened.incrementOrdered();
        }

        /**
         * Looks whether the driver is done with it. If it refused, such as for a host name gone with its host, try
         * later.
         */
        private void finishOpening() {
            if (!isOpening) {
                if (clock.nanoTime() - openingSince >= MAX_CONNECT_NANOS) {
                    startOpening();
                }
                return;
            }
            try {
                if (answers == null) {
                    answers = aeron.getSubscription(answersId);
                }
                if (answers != null) {
                    requests = aeron.getExclusivePublication(requestsId);
                }
                isOpening = requests == null;
            } catch (AeronException e) {
                if (answers == null) {
                    aeron.asyncRemovePublication(requestsId);
                }
                close();
                isOpening = false;
            }
        }

        /** What is still being opened is closed with the Aeron client. */
        private void close() {
            if (requests != null) {
                requests.close();
                requests = null;
            }
            if (answers != null) {
                answers.close();
                answers = null;
            }
        }

        private void add(Slot slot) {
            slot.link = this;
            slot.sent = false;
            slot.previous = last;
            slot.next = null;
            if (last == null) {
                first = slot;
            } else {
                last.next = slot;
            }
            last = slot;
            if (firstWaiting == null) {
                firstWaiting = slot;
            }
        }

        private void remove(Slot slot) {
            if (firstWaiting == slot) {
                firstWaiting = slot.next;
            }
            if (slot.previous == null) {
                first = slot.next;
            } else {
                slot.previous.next = slot.next;
            }
            if (slot.next == null) {
                last = slot.previous;
            } else {
                slot.next.previous = slot.previous;
            }
            slot.link = null;
        }

        private int sendWaiting() {
            int count = 0;
            while (firstWaiting != null && send(firstWaiting)) {
                count++;
            }
            return count;
        }

        /** @param slot the first that waits */
        private boolean send(Slot slot) {
            long result = requests.tryClaim(RfqRequestCodec.ENCODED_LENGTH, claim);
            if (result == Publication.ADMIN_ACTION) {
                // Aeron was only moving to its next buffer.
                result = requests.tryClaim(RfqRequestCodec.ENCODED_LENGTH, claim);
            }
            if (result <= 0) {
                return false;
            }
            slot.sentNanos = clock.nanoTime();
            requestCodec.encode(slot.request, claim.buffer(), claim.offset());
            claim.commit();
            slot.sent = true;
            firstWaiting = slot.next;
            return true;
        }
    }
}
