package org.starquake.rfqload;

import org.agrona.concurrent.IdleStrategy;
import org.starquake.rfq.RfqChannels;

import java.util.concurrent.atomic.AtomicLong;

/**
 * Rests as every thread on a request's way does, and adds up how long the turns took in which there was work. Processor
 * time does not tell how close a thread is to its limit: a Media Driver with many sockets looks for work far more often
 * than it finds any, and that takes time as well.
 */
final class WatchedIdle implements IdleStrategy {
    private final IdleStrategy rest = RfqChannels.idleStrategy();
    /** Only the thread itself writes it. */
    private final AtomicLong workingNanos = new AtomicLong();
    private long turnStart = System.nanoTime();

    @Override
    public void idle(int workCount) {
        if (workCount > 0) {
            long now = System.nanoTime();
            workingNanos.setRelease(workingNanos.getPlain() + now - turnStart);
            turnStart = now;
            rest.reset();
        } else {
            rest.idle();
            turnStart = System.nanoTime();
        }
    }

    @Override
    public void idle() {
        idle(0);
    }

    @Override
    public void reset() {
        rest.reset();
    }

    /** Time in turns that had work, since the start. Any thread may ask. */
    long workingNanos() {
        return workingNanos.getAcquire();
    }
}
