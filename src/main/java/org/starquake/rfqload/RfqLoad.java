package org.starquake.rfqload;

import io.aeron.Aeron;
import io.aeron.ChannelUri;
import io.aeron.CommonContext;
import io.aeron.driver.MediaDriver;
import org.HdrHistogram.Histogram;
import org.agrona.BufferUtil;
import org.agrona.CloseHelper;
import org.agrona.concurrent.SystemNanoClock;
import org.agrona.concurrent.UnsafeBuffer;
import org.agrona.concurrent.status.AtomicCounter;
import org.agrona.concurrent.status.CountersManager;
import org.starquake.rfq.AeronRfqClient;
import org.starquake.rfq.RfqChannels;
import org.starquake.rfq.RfqClientCounters;
import org.starquake.runtime.FreePorts;
import org.starquake.runtime.WatchedIdle;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Locale;
import java.util.SplittableRandom;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.LockSupport;
import java.util.function.Consumer;
import java.util.function.IntSupplier;

/**
 * The simulator's threads and what they share: one that sends, reads and measures, and one for the Media Driver.
 * Neither keeps a core busy for nothing. The first sleeps until the next request is due, but at most 50 us while
 * answers are awaited. Linux adds some 50 us to every sleep. So a request may go out up to about 60 us late, and an
 * answer may lie there for about 100 us before it is read. Both are in the round trip, and the first is also reported
 * by itself, as lateness.
 */
final class RfqLoad implements AutoCloseable {
    private static final long MAX_PARK_NANOS = TimeUnit.MICROSECONDS.toNanos(50);
    private static final long MAX_IDLE_PARK_NANOS = TimeUnit.MILLISECONDS.toNanos(1);
    private static final long CONNECT_NANOS = TimeUnit.SECONDS.toNanos(30);
    /** After the last request is sent. Two attempts are over long before, so what is left then is lost. */
    private static final long MAX_DRAIN_NANOS = TimeUnit.SECONDS.toNanos(5);

    /**
     * Half a term may wait to be sent, which is over 1,300 requests for each connection. The rest wait in the client.
     */
    private static final String REQUEST_TERM_LENGTH = "256k";
    /** Of the echo. A service has its own. */
    private static final String ANSWER_TERM_LENGTH = "1m";

    private final LoadOptions options;
    private final IntSupplier ports;
    private final CountersManager countersManager = new CountersManager(
            new UnsafeBuffer(BufferUtil.allocateDirectAligned(16 * 1024, 64)),
            new UnsafeBuffer(BufferUtil.allocateDirectAligned(4 * 1024, 64)));
    private final RfqClientCounters counters = new RfqClientCounters(countersManager);
    private final AtomicCounter driverWorking = countersManager.newCounter("driverWorkingNanos");
    private final List<EchoService> echoes = new ArrayList<>();
    /** What has to be closed, the last one first. */
    private final Deque<AutoCloseable> opened = new ArrayDeque<>();
    private volatile boolean stopped;
    private Thread driverThread;
    private int instanceCount;
    private AnswerChecker checker;
    private LoadAgent agent;
    private Thread loadThread;
    private Histogram recent;

    /** Opens nothing yet. */
    RfqLoad(LoadOptions options) {
        this(options, FreePorts::udp);
    }

    /** @param ports for each echo, the one for requests and the one for answers */
    RfqLoad(LoadOptions options, IntSupplier ports) {
        this.options = options;
        this.ports = ports;
    }

    /**
     * Opens everything, and starts the load thread. {@link #close} may come from another thread at any time. It waits
     * for this, so that nothing is left open, however far this got.
     */
    private synchronized void start(Runnable work) {
        if (stopped) {
            return;
        }
        List<AeronRfqClient.Instance> instances = options.instances();
        if (options.echoes() > 0) {
            instances = new ArrayList<>();
            for (int i = 1; i <= options.echoes(); i++) {
                AeronRfqClient.Instance at = new AeronRfqClient.Instance("aeron:udp?endpoint=localhost:" + ports.getAsInt(),
                        "aeron:udp?control-mode=response|control=localhost:" + ports.getAsInt() + "|term-length="
                                + ANSWER_TERM_LENGTH);
                EchoService echo = new EchoService(i, at, aeron(RfqChannels.driverContext()));
                opened.push(echo);
                echoes.add(echo);
                instances.add(at);
            }
        }
        instanceCount = instances.size();
        Aeron aeron = aeron(RfqChannels.driverContext()
                .sharedIdleStrategy(new WatchedIdle(RfqChannels.idleStrategy(), driverWorking))
                .sharedThreadFactory(toRun -> driverThread = new Thread(toRun, "rfq-load-driver")));
        checker = options.clientsFrom() == null ? null
                : new AnswerChecker(aeron, options.quotesFrom(), options.clientsFrom(), options.checkOneIn());
        agent = new LoadAgent(aeron, instances.stream().map(RfqLoad::withShortTerms).toList(), options,
                SystemNanoClock.INSTANCE, counters, checker);
        loadThread = new Thread(work, "rfq-load");
        loadThread.setDaemon(true);
        loadThread.start();
    }

    private Aeron aeron(MediaDriver.Context context) {
        MediaDriver driver = MediaDriver.launch(context);
        opened.push(driver);
        Aeron aeron = Aeron.connect(new Aeron.Context().aeronDirectoryName(driver.aeronDirectoryName()));
        opened.push(aeron);
        return aeron;
    }

    private static AeronRfqClient.Instance withShortTerms(AeronRfqClient.Instance at) {
        ChannelUri requests = ChannelUri.parse(at.requestChannel());
        if (!requests.containsKey(CommonContext.TERM_LENGTH_PARAM_NAME)) {
            requests.put(CommonContext.TERM_LENGTH_PARAM_NAME, REQUEST_TERM_LENGTH);
        }
        return new AeronRfqClient.Instance(requests.toString(), at.answerChannel());
    }

    /**
     * Runs all phases.
     *
     * @param onResult hears of each phase when it is done, on this thread
     * @param out      a line each second
     * @return whether nothing happened that must never happen, and it was not stopped before the end
     * @throws IllegalStateException if the instances, or the streams to check against, cannot be reached
     */
    boolean run(Consumer<PhaseResult> onResult, Consumer<String> out) throws InterruptedException {
        boolean right = true;
        List<PhaseRun> runs = new ArrayList<>();
        // All memory up front, so that the load thread finds it ready.
        SplittableRandom random = new SplittableRandom(options.seed());
        for (Phase phase : options.phases()) {
            runs.add(new PhaseRun(new PhaseResult(phase, random.split())));
        }
        AtomicReference<Throwable> failure = new AtomicReference<>();
        start(() -> runAll(runs, failure));
        long checked = 0;
        for (PhaseRun run : runs) {
            while (!stopped && !run.done.await(1, TimeUnit.SECONDS)) {
                out.accept(line(run.result.phase.name()));
            }
            if (stopped) {
                return false;
            }
            if (failure.get() != null) {
                throw new IllegalStateException(failure.get().getMessage(), failure.get());
            }
            right &= run.result.isRight();
            checked += run.result.checks.checked();
            onResult.accept(run.result);
        }
        if (options.quotesFrom() != null && checked == 0) {
            out.accept("NOT RIGHT: not one price could be checked");
            return false;
        }
        return right;
    }

    private void runAll(List<PhaseRun> runs, AtomicReference<Throwable> failure) {
        try {
            awaitConnections();
            ThreadTimes times = new ThreadTimes(Thread.currentThread(), driverThread, driverWorking);
            for (PhaseRun run : runs) {
                long quietUntil = System.nanoTime() + run.result.phase.pauseNanos();
                while (System.nanoTime() - quietUntil < 0 && !stopped) {
                    turn();
                }
                times.start(run.result);
                agent.start(run.result);
                while (!agent.hasAllSent() && !stopped) {
                    turn();
                }
                long giveUpAt = System.nanoTime() + MAX_DRAIN_NANOS;
                while (agent.isWaitingForAnswers() && System.nanoTime() - giveUpAt < 0 && !stopped) {
                    turn();
                }
                times.stop(run.result);
                // Then only the checker has something left.
                while (!agent.isDone() && System.nanoTime() - giveUpAt < 0 && !stopped) {
                    turn();
                }
                if (stopped) {
                    return;
                }
                agent.finish();
                run.done.countDown();
            }
        } catch (Throwable e) {
            // Also an error: the thread that reports would otherwise wait for ever.
            failure.set(e);
            runs.forEach(run -> run.done.countDown());
        }
    }

    private void turn() {
        if (agent.doWork() == 0) {
            long most = agent.isWaitingForAnswers() ? MAX_PARK_NANOS : MAX_IDLE_PARK_NANOS;
            long until = agent.untilNextDue(most);
            if (until > 0) {
                LockSupport.parkNanos(Math.min(until, most));
            }
        }
    }

    private void awaitConnections() {
        long giveUpAt = System.nanoTime() + CONNECT_NANOS;
        while (!stopped && (!agent.isConnected(instanceCount) || checker != null && !checker.isReady())) {
            for (EchoService echo : echoes) {
                // It may be that it cannot open the stream for its answers. Then we would never be connected.
                if (echo.failure() != null) {
                    throw new IllegalStateException("the echo failed: " + echo.failure().getMessage(), echo.failure());
                }
            }
            if (System.nanoTime() - giveUpAt > 0) {
                throw new IllegalStateException(agent.isConnected(instanceCount)
                        ? "have not heard all clients and all tiers' streams" : "not connected to every RFQ instance");
            }
            turn();
        }
    }

    private String line(String phase) {
        recent = agent.recentRoundTrips.getIntervalHistogram(recent);
        boolean none = recent.getTotalCount() == 0;
        return String.format(Locale.ROOT, "%-10s sent=%d answered=%d unanswered=%d second=%d | last second: %d answers, "
                        + "p50=%d us, p99=%d us, max=%d us", phase, counters.asked.get(), counters.answered.get(),
                counters.unanswered.get(), counters.secondAttempts.get(), recent.getTotalCount(),
                none ? 0 : recent.getValueAtPercentile(50) / 1_000, none ? 0 : recent.getValueAtPercentile(99) / 1_000,
                none ? 0 : recent.getMaxValue() / 1_000);
    }

    /** Any thread may call it, more than once. Nothing is closed under the load thread: it stops first. */
    @Override
    public void close() {
        stopped = true;
        synchronized (this) {
            if (loadThread != null) {
                joinLoadThread();
            }
            while (!opened.isEmpty()) {
                CloseHelper.quietClose(opened.pop());
            }
        }
    }

    private void joinLoadThread() {
        boolean interrupted = false;
        while (loadThread.isAlive()) {
            try {
                loadThread.join();
            } catch (InterruptedException e) {
                interrupted = true;
            }
        }
        if (interrupted) {
            Thread.currentThread().interrupt();
        }
    }

    /** The latch hands the result from the load thread to the one that reports. */
    private record PhaseRun(PhaseResult result, CountDownLatch done) {
        private PhaseRun(PhaseResult result) {
            this(result, new CountDownLatch(1));
        }
    }
}
