package org.starquake.rfqload;

import java.lang.management.ManagementFactory;
import java.lang.management.ThreadMXBean;

/** The processor time of the two threads that do the work, and of the whole process, since the last look. */
final class ThreadTimes {
    private static final ThreadMXBean THREADS = ManagementFactory.getThreadMXBean();
    private static final com.sun.management.OperatingSystemMXBean SYSTEM =
            (com.sun.management.OperatingSystemMXBean) ManagementFactory.getOperatingSystemMXBean();

    private final long loadThreadId;
    private final long driverThreadId;
    private final WatchedIdle driverIdle;
    private long start;
    private long load;
    private long driver;
    private long driverWorking;
    private long process;

    ThreadTimes(Thread loadThread, Thread driverThread, WatchedIdle driverIdle) {
        loadThreadId = loadThread.threadId();
        driverThreadId = driverThread.threadId();
        this.driverIdle = driverIdle;
    }

    void start(PhaseResult result) {
        result.machineLoad = SYSTEM.getSystemLoadAverage();
        start = System.nanoTime();
        load = THREADS.getThreadCpuTime(loadThreadId);
        driver = THREADS.getThreadCpuTime(driverThreadId);
        driverWorking = driverIdle.workingNanos();
        process = SYSTEM.getProcessCpuTime();
    }

    void stop(PhaseResult result) {
        double took = System.nanoTime() - start;
        result.loadThreadBusy = (THREADS.getThreadCpuTime(loadThreadId) - load) / took;
        result.driverThreadBusy = (THREADS.getThreadCpuTime(driverThreadId) - driver) / took;
        result.driverThreadWorking = (driverIdle.workingNanos() - driverWorking) / took;
        result.processBusy = (SYSTEM.getProcessCpuTime() - process) / took;
    }
}
