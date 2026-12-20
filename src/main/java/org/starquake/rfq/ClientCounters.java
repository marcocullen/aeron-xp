package org.starquake.rfq;

import org.agrona.concurrent.status.AtomicCounter;
import org.agrona.concurrent.status.CountersManager;

/** What happened to the messages about clients that reached this instance. Only the thread that reads them writes these. */
public final class ClientCounters {
    public final AtomicCounter received;

    // Every received message is counted in exactly one of these.
    public final AtomicCounter malformed;
    /** A value outside its limits, or a list that is not the control service's. */
    public final AtomicCounter refused;
    /** Nearly all of them: the control service repeats every client every 5 seconds. */
    public final AtomicCounter notNewer;
    /** The service thread was too far behind. The next round brings it again. */
    public final AtomicCounter ringFull;
    /** New or changed clients, handed to the service thread. */
    public final AtomicCounter forwarded;
    /** How many clients there are, once a second, handed to the service thread. */
    public final AtomicCounter lists;

    public ClientCounters(CountersManager counters) {
        received = counters.newCounter("clientsReceived");
        malformed = counters.newCounter("clientsMalformed");
        refused = counters.newCounter("clientsRefused");
        notNewer = counters.newCounter("clientsNotNewer");
        ringFull = counters.newCounter("clientsRingFull");
        forwarded = counters.newCounter("clientsForwarded");
        lists = counters.newCounter("clientLists");
    }

    @Override
    public String toString() {
        return "clients: received=" + received.get() + " malformed=" + malformed.get() + " refused=" + refused.get()
                + " notNewer=" + notNewer.get() + " ringFull=" + ringFull.get() + " forwarded=" + forwarded.get()
                + " lists=" + lists.get();
    }
}
