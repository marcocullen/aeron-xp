package org.starquake.rfq;

import org.agrona.concurrent.status.AtomicCounter;
import org.agrona.concurrent.status.CountersManager;

import java.util.Arrays;
import java.util.stream.Collectors;

/**
 * What the service thread did. Only that thread writes these, with {@code incrementOrdered}, and any thread may read them.
 * None ever goes down, because the dashboard takes that for a restart.
 */
public final class RfqCounters {
    /**
     * How long the Media Driver's thread had something to do. Only that thread writes it, so it is made where the driver is
     * started.
     */
    public static final String DRIVER_WORKING_NANOS = "driverWorkingNanos";

    /** How long our own thread had something to do. Its share of the time says how close it is to its limit. */
    public final AtomicCounter serviceWorkingNanos;
    /** 1 once every client has been heard of, and then for good. Until then every answer is {@code NOT_READY}. */
    public final AtomicCounter ready;

    public final AtomicCounter quotesReceived;
    // Every quote received is counted in exactly one of these.
    public final AtomicCounter quotesMalformed;
    /** A pair we do not know, or another tier's quote. */
    public final AtomicCounter quotesRefused;
    /** Of an engine that has been replaced: a newer one has priced this pair already. */
    public final AtomicCounter quotesSuperseded;
    public final AtomicCounter quotesKept;

    /** Gaps in an engine's sequence: we were too slow, or the network lost them. The next repeat heals it. */
    public final AtomicCounter quotesMissed;
    /** Turns in which quotes may still have been waiting when we went on to the requests. */
    public final AtomicCounter quoteBoundReached;
    /** Engines that went, once for each tier. Their prices went with them. */
    public final AtomicCounter enginesLost;

    public final AtomicCounter requestsReceived;
    // Every request received is counted in exactly one of these: not readable, answered with one of the statuses, or
    // answered in vain. An answer counts as its status only once it has gone out.
    public final AtomicCounter requestsUnreadable;
    private final AtomicCounter[] answered = new AtomicCounter[RfqStatus.values().length + 1];
    /** The session would not take the answer. */
    public final AtomicCounter answersDropped;

    // Why an answer was BUSY, whether or not the session took it.
    /** The client asks more often than it may. */
    public final AtomicCounter busyOverRate;
    /** We are too far behind. */
    public final AtomicCounter busyWaiting;

    /** Sessions whose answer stream became usable. */
    public final AtomicCounter sessionsOpened;
    /** Those of them that have gone. */
    public final AtomicCounter sessionsClosed;
    /** Sessions that cannot be answered: Aeron would not open a stream to them, such as when they named none. */
    public final AtomicCounter sessionsRefused;

    public RfqCounters(CountersManager counters) {
        serviceWorkingNanos = counters.newCounter("serviceWorkingNanos");
        ready = counters.newCounter("ready");
        quotesReceived = counters.newCounter("quotesReceived");
        quotesMalformed = counters.newCounter("quotesMalformed");
        quotesRefused = counters.newCounter("quotesRefused");
        quotesSuperseded = counters.newCounter("quotesSuperseded");
        quotesKept = counters.newCounter("quotesKept");
        quotesMissed = counters.newCounter("quotesMissed");
        quoteBoundReached = counters.newCounter("quoteBoundReached");
        enginesLost = counters.newCounter("enginesLost");
        requestsReceived = counters.newCounter("requestsReceived");
        requestsUnreadable = counters.newCounter("requestsUnreadable");
        for (RfqStatus status : RfqStatus.values()) {
            answered[status.id] = counters.newCounter("answered" + camelCase(status));
        }
        answersDropped = counters.newCounter("answersDropped");
        busyOverRate = counters.newCounter("busyOverRate");
        busyWaiting = counters.newCounter("busyWaiting");
        sessionsOpened = counters.newCounter("sessionsOpened");
        sessionsClosed = counters.newCounter("sessionsClosed");
        sessionsRefused = counters.newCounter("sessionsRefused");
    }

    /** {@code NO_MATCH} to {@code NoMatch}. */
    private static String camelCase(RfqStatus status) {
        return Arrays.stream(status.name().split("_"))
                .map(word -> word.charAt(0) + word.substring(1).toLowerCase())
                .collect(Collectors.joining());
    }

    /** Answers that went out with this status. */
    public AtomicCounter answered(RfqStatus status) {
        return answered[status.id];
    }

    AtomicCounter answered(int statusId) {
        return answered[statusId];
    }

    @Override
    public String toString() {
        StringBuilder text = new StringBuilder((ready.get() == 0 ? "not ready" : "ready")
                + " | quotes: received=" + quotesReceived.get()
                + " malformed=" + quotesMalformed.get() + " refused=" + quotesRefused.get()
                + " superseded=" + quotesSuperseded.get() + " kept=" + quotesKept.get()
                + " missed=" + quotesMissed.get() + " boundReached=" + quoteBoundReached.get()
                + " enginesLost=" + enginesLost.get()
                + " | requests: received=" + requestsReceived.get() + " unreadable=" + requestsUnreadable.get());
        for (RfqStatus status : RfqStatus.values()) {
            text.append(' ').append(status).append('=').append(answered(status).get());
        }
        return text.append(" dropped=").append(answersDropped.get())
                .append(" busyOverRate=").append(busyOverRate.get())
                .append(" busyWaiting=").append(busyWaiting.get())
                .append(" | sessions: opened=").append(sessionsOpened.get())
                .append(" closed=").append(sessionsClosed.get())
                .append(" refused=").append(sessionsRefused.get()).toString();
    }
}
