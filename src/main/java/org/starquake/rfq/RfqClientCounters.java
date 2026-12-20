package org.starquake.rfq;

import org.agrona.concurrent.status.AtomicCounter;
import org.agrona.concurrent.status.CountersManager;

/** What an RFQ client saw. Only the thread that owns the client writes these. Clients on one thread may share them. */
public final class RfqClientCounters {
    /** Taken by {@link RfqClient#ask}. Each is heard of again in exactly one way: answered, or not. */
    public final AtomicCounter asked;
    public final AtomicCounter answered;
    public final AtomicCounter unanswered;

    /** Attempts given up on because no answer came in time. */
    public final AtomicCounter timeouts;
    /** Attempts given up on because the connection to the instance went away. */
    public final AtomicCounter disconnected;
    /** Requests that were asked again, at another instance. */
    public final AtomicCounter secondAttempts;
    /** Times that an instance was left for another one. */
    public final AtomicCounter moves;
    /** Times that the streams to an instance were opened anew, because it had gone. */
    public final AtomicCounter reopened;
    /**
     * Attempts that could not go out at once, because the window was full. They are kept and sent as soon as possible.
     */
    public final AtomicCounter backPressured;

    // Not taken by ask.
    public final AtomicCounter notConnected;
    public final AtomicCounter tooManyInFlight;

    // Answers that were dropped.
    /** To an attempt that had been given up on. */
    public final AtomicCounter late;
    /** To an attempt that had its answer. */
    public final AtomicCounter duplicate;
    /** With an id that was never sent to that instance, or with the id of another client's request. */
    public final AtomicCounter wrong;
    public final AtomicCounter malformed;

    public RfqClientCounters(CountersManager counters) {
        asked = counters.newCounter("rfqAsked");
        answered = counters.newCounter("rfqAnswered");
        unanswered = counters.newCounter("rfqUnanswered");
        timeouts = counters.newCounter("rfqTimeouts");
        disconnected = counters.newCounter("rfqDisconnected");
        secondAttempts = counters.newCounter("rfqSecondAttempts");
        moves = counters.newCounter("rfqMoves");
        reopened = counters.newCounter("rfqReopened");
        backPressured = counters.newCounter("rfqBackPressured");
        notConnected = counters.newCounter("rfqNotConnected");
        tooManyInFlight = counters.newCounter("rfqTooManyInFlight");
        late = counters.newCounter("rfqLate");
        duplicate = counters.newCounter("rfqDuplicate");
        wrong = counters.newCounter("rfqWrong");
        malformed = counters.newCounter("rfqMalformed");
    }

    @Override
    public String toString() {
        return "rfqAsked=" + asked.get()
                + " rfqAnswered=" + answered.get() + " rfqUnanswered=" + unanswered.get()
                + " rfqTimeouts=" + timeouts.get() + " rfqDisconnected=" + disconnected.get()
                + " rfqSecondAttempts=" + secondAttempts.get() + " rfqMoves=" + moves.get()
                + " rfqReopened=" + reopened.get()
                + " rfqBackPressured=" + backPressured.get() + " rfqNotConnected=" + notConnected.get()
                + " rfqTooManyInFlight=" + tooManyInFlight.get() + " rfqLate=" + late.get()
                + " rfqDuplicate=" + duplicate.get() + " rfqWrong=" + wrong.get()
                + " rfqMalformed=" + malformed.get();
    }
}
