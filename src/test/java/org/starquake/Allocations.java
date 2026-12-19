package org.starquake;

import com.sun.management.ThreadMXBean;

import java.lang.management.ManagementFactory;

/** Counts what this thread allocates. */
public final class Allocations {
    private static final ThreadMXBean THREADS = (ThreadMXBean) ManagementFactory.getThreadMXBean();

    private Allocations() {
    }

    /** @return the bytes that {@code work} allocates when it runs for the second time, so once it is warm */
    public static long onceWarm(Runnable work) {
        work.run();
        long before = THREADS.getCurrentThreadAllocatedBytes();
        work.run();
        return THREADS.getCurrentThreadAllocatedBytes() - before;
    }
}
