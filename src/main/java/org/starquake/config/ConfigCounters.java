package org.starquake.config;

import org.agrona.concurrent.status.AtomicCounter;
import org.agrona.concurrent.status.CountersManager;

/**
 * What happened to the configuration messages that reached this process. Only the config thread writes these. All of a
 * process's counters are reported by label, so these start with {@code config} to differ from those for quotes.
 */
public final class ConfigCounters {
    public final AtomicCounter received;

    // Every received message is counted in exactly one of these.
    public final AtomicCounter malformed;
    /** A value outside its limits, or a pair or tier we do not know. */
    public final AtomicCounter refused;
    /** Nearly all of them: the service repeats everything every second. */
    public final AtomicCounter notNewer;
    /** The pricing thread was too far behind. The next repeat brings it again. */
    public final AtomicCounter ringFull;
    /** Handed to the pricing thread. */
    public final AtomicCounter forwarded;

    public ConfigCounters(CountersManager counters) {
        received = counters.newCounter("configReceived");
        malformed = counters.newCounter("configMalformed");
        refused = counters.newCounter("configRefused");
        notNewer = counters.newCounter("configNotNewer");
        ringFull = counters.newCounter("configRingFull");
        forwarded = counters.newCounter("configForwarded");
    }

    @Override
    public String toString() {
        return "configReceived=" + received.get() + " configMalformed=" + malformed.get()
                + " configRefused=" + refused.get() + " configNotNewer=" + notNewer.get()
                + " configRingFull=" + ringFull.get() + " configForwarded=" + forwarded.get();
    }
}
