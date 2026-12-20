package org.starquake.rfq;

import io.aeron.Aeron;
import io.aeron.AeronCounters;
import io.aeron.ExclusivePublication;
import io.aeron.Image;
import io.aeron.Publication;
import io.aeron.exceptions.AeronException;
import io.aeron.logbuffer.BufferClaim;
import org.agrona.concurrent.status.CountersReader;

/**
 * One client connection: the image its requests arrive on, and the stream for its answers, which lives exactly as long.
 * Only for the service thread, and nothing here waits for the driver.
 *
 * <p>Its requests are not read before its answers have somewhere to go. Until then they stay in Aeron's buffer, and when
 * that is full Aeron holds the client back. So they are answered late rather than never, and take no memory of ours.
 */
final class RfqSession {
    private static final long NOT_ASKED = Aeron.NULL_VALUE;

    private final Aeron aeron;
    private final String answerChannel;
    private final RfqCounters counters;
    final Image requests;

    /** Of the answer stream that we asked the driver for. */
    private long registrationId = NOT_ASKED;
    private ExclusivePublication answers;
    private boolean refused;
    private boolean usable;

    /** The driver's counter of how far requests have arrived. */
    private int arrivedCounterId = CountersReader.NULL_COUNTER_ID;
    /** All requests up to this position were here at {@link #markTime}. */
    private long markPosition;
    private long markTime;

    RfqSession(Aeron aeron, String answerChannel, Image requests, RfqCounters counters) {
        this.aeron = aeron;
        this.answerChannel = answerChannel;
        this.requests = requests;
        this.counters = counters;
    }

    /**
     * Takes the next step in opening or closing the answer stream. Call it every turn.
     *
     * @return false once the session is over and everything is closed
     */
    boolean lookAfter() {
        boolean gone = requests.isClosed();
        boolean opening = answers == null && !refused;
        if (opening && !(gone && registrationId == NOT_ASKED)) {
            open();
        }
        if (gone) {
            return !close();
        }
        // isConnected alone is not enough: it may be another session's doing.
        if (!usable && answers != null && answers.isConnected()
                && answers.availableWindow() >= RfqAnswerCodec.MAX_ENCODED_LENGTH) {
            usable = true;
            counters.sessionsOpened.incrementOrdered();
            arrivedCounterId = aeron.countersReader().findByTypeIdAndRegistrationId(
                    AeronCounters.DRIVER_RECEIVER_HWM_TYPE_ID, requests.correlationId());
        }
        return true;
    }

    private void open() {
        try {
            if (registrationId == NOT_ASKED) {
                registrationId = aeron.asyncAddExclusivePublication(
                        RfqChannels.answersTo(answerChannel, requests.correlationId()), RfqChannels.ANSWER_STREAM_ID);
            } else {
                // Null as long as the driver has not answered.
                answers = aeron.getExclusivePublication(registrationId);
            }
        } catch (AeronException e) {
            // The session is gone already, or it did not say where its answers should go.
            refused = true;
            counters.sessionsRefused.incrementOrdered();
        }
    }

    /** @return false if it is still being opened: only what is open can be closed */
    private boolean close() {
        if (answers != null) {
            answers.close();
            if (usable) {
                counters.sessionsClosed.incrementOrdered();
            }
            return true;
        }
        return refused || registrationId == NOT_ASKED;
    }

    /** Whether its requests can be read. Once they can, they always can. */
    boolean isUsable() {
        return usable;
    }

    /** Call it each time before reading requests. It marks how far they have arrived, once those before the last mark are read. */
    void mark(long now) {
        long read = requests.position();
        if (read >= markPosition) {
            markPosition = arrivedCounterId == CountersReader.NULL_COUNTER_ID ? read
                    : aeron.countersReader().getCounterValue(arrivedCounterId);
            markTime = now;
        }
    }

    /** How long the request that ends at this position has waited here at least, by the last mark. */
    long hasWaited(long position, long now) {
        return position <= markPosition ? now - markTime : 0;
    }

    /** @return false if its stream takes nothing now. There is no point in waiting: others want answers too */
    boolean claim(int length, BufferClaim claim) {
        long result = answers.tryClaim(length, claim);
        if (result == Publication.ADMIN_ACTION) {
            // Aeron was only moving to its next buffer. The second attempt normally succeeds.
            result = answers.tryClaim(length, claim);
        }
        return result > 0;
    }
}
