package org.starquake.rfqload;

import org.starquake.refdata.ClientTier;
import org.starquake.rfq.RfqStatus;

import java.util.Locale;
import java.util.SplittableRandom;
import java.util.StringJoiner;
import java.util.concurrent.TimeUnit;

/**
 * Everything seen in one phase. The load thread fills it in, and hands it over when the phase is done. Every request
 * that was due is in exactly one of: not sent, answered (by status), unanswered, or lost, which must not happen.
 */
final class PhaseResult {
    /** Which gave way first. Only one of them: if the simulator did, it says nothing about the service. */
    enum GaveWay {
        NOTHING,
        /** The simulator sent late, or one of its threads was nearly always busy. The figures are a lower bound. */
        SIMULATOR,
        /** Something was not answered, or refused as too much, or the round trip is over the target. */
        SERVICE
    }

    /** The target of docs/RFQ.md, "How many clients". */
    static final long TARGET_P99_NANOS = TimeUnit.MILLISECONDS.toNanos(1);
    /** Sending later than this, for one in a hundred, would be a good part of the target by itself. */
    static final long MAX_LATENESS_P99_NANOS = TimeUnit.MICROSECONDS.toNanos(500);
    static final double MAX_BUSY = 0.85;

    final Phase phase;

    long due;
    long sent;
    long notSent;
    /** By {@link RfqStatus#id}. */
    final long[] answers = new long[RfqStatus.values().length + 1];
    long unanswered;
    /** Nothing was heard of these, not even that nobody answered. A mistake in our own client. */
    long lost;

    // Answers that should never come.
    /** To a request that we do not know, or have heard about already. */
    long unmatched;
    /** About something that was not asked for, or by somebody else. */
    long wrong;

    /** From the client that nearly all requests come from in that scenario. */
    long heavySent;
    long heavyBusy;

    // What the RFQ clients counted in this phase.
    long timeouts;
    long disconnected;
    long secondAttempts;
    long moves;
    long backPressured;
    long late;
    long malformed;

    /** From when the request was due, and from when it was sent, until the answer was here. */
    final Times fromTimetable = new Times();
    final Times fromSend = new Times();
    /** How long after it was due a request was sent. */
    final Times lateness = new Times();
    /** By tier, with those whose tier we do not know at 0. */
    final JourneyTimes[] journeys = new JourneyTimes[ClientTier.COUNT];
    final AnswerChecker.Result checks = new AnswerChecker.Result();

    long startNanos;
    long lastSentNanos;
    /** Share of one processor thread, from the start until the last answer. */
    double loadThreadBusy;
    double driverThreadBusy;
    /** The share of the time that the Media Driver's thread had something to do, see {@link org.starquake.runtime.WatchedIdle}. */
    double driverThreadWorking;
    double processBusy;
    double machineLoad;

    PhaseResult(Phase phase, SplittableRandom random) {
        this.phase = phase;
        for (int i = 0; i < journeys.length; i++) {
            journeys[i] = new JourneyTimes(random);
        }
    }

    long answered() {
        long sum = 0;
        for (long count : answers) {
            sum += count;
        }
        return sum;
    }

    long answers(RfqStatus status) {
        return answers[status.id];
    }

    double sentPerSecond() {
        long took = Math.max(lastSentNanos - startNanos, phase.durationNanos());
        return sent * 1e9 / took;
    }

    boolean isAccountedFor() {
        return due == phase.requests() && due == sent + notSent && sent == answered() + unanswered && lost == 0;
    }

    /**
     * Whether nothing happened that must never happen, whatever the load. If prices were looked at and not one could be
     * checked, that is not right either: it would look the same if all were wrong.
     */
    boolean isRight() {
        return isAccountedFor() && unmatched == 0 && wrong == 0 && malformed == 0 && checks.wrong == 0
                && (checks.checked() > 0 || checks.notChecked() == 0);
    }

    GaveWay gaveWay() {
        if (lateness.percentile(99) > MAX_LATENESS_P99_NANOS
                || Math.max(loadThreadBusy, driverThreadWorking) > MAX_BUSY) {
            return GaveWay.SIMULATOR;
        }
        // The one client that asks for too much is meant to be refused.
        boolean refused = answers(RfqStatus.BUSY) > heavyBusy;
        return notSent > 0 || unanswered > 0 || timeouts > 0 || disconnected > 0 || refused || answers(RfqStatus.NOT_READY) > 0
                || fromTimetable.percentile(99) >= TARGET_P99_NANOS ? GaveWay.SERVICE : GaveWay.NOTHING;
    }

    /** One line. All times in nanoseconds. */
    String toJson() {
        StringJoiner statuses = new StringJoiner(",", "{", "}");
        for (RfqStatus status : RfqStatus.values()) {
            statuses.add("\"" + status + "\":" + answers(status));
        }
        StringJoiner tiers = new StringJoiner(",", "{", "}");
        for (int tierId = 0; tierId < journeys.length; tierId++) {
            tiers.add("\"" + (tierId == 0 ? "Unknown" : ClientTier.of(tierId).label) + "\":" + journeys[tierId].toJson());
        }
        return String.format(Locale.ROOT, "{\"phase\":\"%s\",\"seconds\":%.3f,\"requestedPerSecond\":%.1f,"
                        + "\"sentPerSecond\":%.1f,\"due\":%d,\"sent\":%d,\"notSent\":%d,\"answered\":%d,\"answers\":%s,"
                        + "\"unanswered\":%d,\"lost\":%d,\"timeouts\":%d,\"disconnected\":%d,\"secondAttempts\":%d,"
                        + "\"moves\":%d,\"backPressured\":%d,\"late\":%d,\"unmatched\":%d,\"wrong\":%d,\"malformed\":%d,"
                        + "\"heavyClient\":{\"sent\":%d,\"BUSY\":%d},"
                        + "\"roundTripFromTimetableNanos\":%s,\"roundTripFromSendNanos\":%s,\"latenessNanos\":%s,"
                        + "\"busy\":{\"loadThread\":%.3f,\"driverThread\":%.3f,\"driverThreadWorking\":%.3f,\"wholeProcess\":%.3f},"
                        + "\"machineLoad\":%.2f,"
                        + "\"vendorToClient\":%s,\"checks\":%s,\"accountedFor\":%b,\"right\":%b,\"gaveWay\":\"%s\"}",
                phase.name(), phase.durationNanos() / 1e9, phase.perSecond(), sentPerSecond(), due, sent, notSent,
                answered(), statuses, unanswered, lost, timeouts, disconnected, secondAttempts, moves, backPressured, late,
                unmatched, wrong, malformed, heavySent, heavyBusy, fromTimetable.toJson(), fromSend.toJson(),
                lateness.toJson(), loadThreadBusy, driverThreadBusy, driverThreadWorking, processBusy,
                machineLoad, tiers, checks.toJson(),
                isAccountedFor(), isRight(), gaveWay());
    }

    /** For people. */
    String summary() {
        return String.format(Locale.ROOT, "%s: %.0f/s asked for, %.0f/s sent, %d of %d answered, %d quoted, %d busy, "
                        + "%d unanswered, %d timeouts, round trip p50/p99/p99.9/max %s/%s/%s/%s us, sent late p99 %s us, "
                        + "busy %.0f%% + %.0f%% (%.0f%% with work), gave way: %s, %s%s",
                phase.name(), phase.perSecond(), sentPerSecond(), answered(), due, answers(RfqStatus.QUOTED),
                answers(RfqStatus.BUSY), unanswered, timeouts, micros(fromTimetable.percentile(50)),
                micros(fromTimetable.percentile(99)), micros(fromTimetable.percentile(99.9)),
                micros(fromTimetable.max()), micros(lateness.percentile(99)), 100 * loadThreadBusy,
                100 * driverThreadBusy, 100 * driverThreadWorking, gaveWay().name().toLowerCase(Locale.ROOT),
                checks.summary(),
                isRight() ? "" : " | NOT RIGHT: " + sent + " sent, " + notSent + " not sent, " + lost + " lost, "
                        + unmatched + " unmatched, " + wrong + " wrong, " + malformed + " malformed " + checks.examples);
    }

    private static String micros(long nanos) {
        return Long.toString(Math.round(nanos / 1e3));
    }
}
