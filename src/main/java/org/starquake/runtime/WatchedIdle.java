package org.starquake.runtime;

import org.agrona.concurrent.IdleStrategy;
import org.agrona.concurrent.status.AtomicCounter;

/**
 * Rests as another strategy does, and adds up how long the turns took in which there was work. Processor time does not
 * tell how close a thread is to its limit: a Media Driver with many sockets looks for work far more often than it finds
 * any, and that takes time as well.
 */
public final class WatchedIdle implements IdleStrategy {
    private final IdleStrategy rest;
    private final AtomicCounter workingNanos;
    private long turnStart = System.nanoTime();

    /**
     * @param workingNanos time in turns that had work, since the start. Only the thread that idles writes it, and any may
     *                     read it
     */
    public WatchedIdle(IdleStrategy rest, AtomicCounter workingNanos) {
        this.rest = rest;
        this.workingNanos = workingNanos;
    }

    @Override
    public void idle(int workCount) {
        if (workCount > 0) {
            long now = System.nanoTime();
            workingNanos.getAndAddOrdered(now - turnStart);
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
}
