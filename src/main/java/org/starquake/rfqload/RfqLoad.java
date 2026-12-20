package org.starquake.rfqload;

import io.aeron.Aeron;
import io.aeron.driver.MediaDriver;
import org.HdrHistogram.Histogram;
import org.agrona.BufferUtil;
import org.agrona.concurrent.SystemNanoClock;
import org.agrona.concurrent.UnsafeBuffer;
import org.agrona.concurrent.status.CountersManager;
import org.starquake.rfq.AeronRfqClient;
import org.starquake.rfq.RfqChannels;
import org.starquake.rfq.RfqClientCounters;

import java.io.IOException;
import java.net.DatagramSocket;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.SplittableRandom;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.LockSupport;
import java.util.function.Consumer;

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

    private final LoadOptions options;
    private final int instanceCount;
    private final List<EchoService> echoes = new ArrayList<>();
    private final RfqClientCounters counters = new RfqClientCounters(new CountersManager(
            new UnsafeBuffer(BufferUtil.allocateDirectAligned(16 * 1024, 64)),
            new UnsafeBuffer(BufferUtil.allocateDirectAligned(4 * 1024, 64))));
    private final AtomicReference<Thread> driverThread = new AtomicReference<>();
    private final WatchedIdle driverIdle = new WatchedIdle();
    private final MediaDriver driver;
    private final Aeron aeron;
    private final AnswerChecker checker;
    private final LoadAgent agent;
    private Histogram recent;

    RfqLoad(LoadOptions options) {
        this.options = options;
        List<AeronRfqClient.Instance> instances = options.instances();
        if (options.echoes() > 0) {
            instances = new ArrayList<>();
            for (int i = 1; i <= options.echoes(); i++) {
                AeronRfqClient.Instance at = new AeronRfqClient.Instance("aeron:udp?endpoint=localhost:" + freePort(),
                        "aeron:udp?control-mode=response|control=localhost:" + freePort());
                echoes.add(new EchoService(i, at));
                instances.add(at);
            }
        }
        instanceCount = instances.size();
        driver = MediaDriver.launch(RfqChannels.driverContext()
                .sharedIdleStrategy(driverIdle)
                .sharedThreadFactory(work -> {
                    driverThread.set(new Thread(work, "rfq-load-driver"));
                    return driverThread.get();
                }));
        aeron = Aeron.connect(new Aeron.Context().aeronDirectoryName(driver.aeronDirectoryName()));
        checker = options.clientsFrom() == null ? null
                : new AnswerChecker(aeron, options.quotesFrom(), options.clientsFrom(), options.checkOneIn());
        agent = new LoadAgent(aeron, instances, options, SystemNanoClock.INSTANCE, counters, checker);
    }

    /**
     * Runs all phases.
     *
     * @param onResult hears of each phase when it is done, on this thread
     * @param out      a line each second
     * @return whether nothing happened that must never happen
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
        AtomicReference<RuntimeException> failure = new AtomicReference<>();
        Thread loadThread = new Thread(() -> runAll(runs, failure), "rfq-load");
        loadThread.setDaemon(true);
        loadThread.start();
        for (PhaseRun run : runs) {
            while (!run.done.await(1, TimeUnit.SECONDS)) {
                out.accept(line(run.result.phase.name()));
            }
            if (failure.get() != null) {
                throw failure.get();
            }
            right &= run.result.isRight();
            onResult.accept(run.result);
        }
        loadThread.join();
        return right;
    }

    private void runAll(List<PhaseRun> runs, AtomicReference<RuntimeException> failure) {
        try {
            awaitConnections();
            ThreadTimes times = new ThreadTimes(Thread.currentThread(), driverThread.get(), driverIdle);
            for (PhaseRun run : runs) {
                long quietUntil = System.nanoTime() + run.result.phase.pauseNanos();
                while (System.nanoTime() - quietUntil < 0) {
                    turn();
                }
                times.start(run.result);
                agent.start(run.result);
                while (!agent.hasAllSent()) {
                    turn();
                }
                long giveUpAt = System.nanoTime() + MAX_DRAIN_NANOS;
                while (!agent.isDone() && System.nanoTime() - giveUpAt < 0) {
                    turn();
                }
                times.stop(run.result);
                agent.finish();
                run.done.countDown();
            }
        } catch (RuntimeException e) {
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
        while (!agent.isConnected(instanceCount) || checker != null && !checker.isReady()) {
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

    /** Below those that the system gives out by itself, as the echo opens one only when the first connection comes. */
    private static int freePort() {
        for (int attempt = 0; attempt < 100; attempt++) {
            int port = ThreadLocalRandom.current().nextInt(15_000, 32_000);
            try (DatagramSocket socket = new DatagramSocket(port)) {
                return socket.getLocalPort();
            } catch (IOException e) {
                // Taken. Try another.
            }
        }
        throw new IllegalStateException("no free port");
    }

    @Override
    public void close() {
        agent.close();
        aeron.close();
        driver.close();
        echoes.forEach(EchoService::close);
    }

    /** The latch hands the result from the load thread to the one that reports. */
    private record PhaseRun(PhaseResult result, CountDownLatch done) {
        private PhaseRun(PhaseResult result) {
            this(result, new CountDownLatch(1));
        }
    }
}
