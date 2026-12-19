package org.starquake.control;

import io.aeron.Publication;
import io.aeron.logbuffer.BufferClaim;
import org.starquake.config.TierConfig;
import org.starquake.config.TierConfigCodec;

import java.util.BitSet;
import java.util.concurrent.TimeUnit;

/**
 * Sends what is set to the pricing instances: a change at once, and everything once a second. It compares what there is
 * with what it has sent, so there is no queue to fill up. A cell that could not be sent stays marked until it is, and
 * then goes out with its newest values.
 */
final class ConfigSender {
    private static final long REPEAT_INTERVAL_NANOS = TimeUnit.SECONDS.toNanos(1);
    /** All cells at once would be a burst of 140. In between, the caller reads quotes. */
    static final int SENDS_PER_CALL = 10;

    private final Publication publication;
    private final TierConfigCodec codec = new TierConfigCodec();
    private final BufferClaim claim = new BufferClaim();
    private final BitSet changed = new BitSet();
    private final BitSet repeats = new BitSet();
    private TierConfig[] cells = {};
    private long nextRepeatNanos;

    ConfigSender(Publication publication, long now) {
        this.publication = publication;
        nextRepeatNanos = now + REPEAT_INTERVAL_NANOS;
    }

    /** @param latest from {@link ConfigStore#cells}, where a cell that has changed is another object */
    int send(TierConfig[] latest, long now) {
        if (latest != cells) {
            for (int i = 0; i < latest.length; i++) {
                if (i >= cells.length || latest[i] != cells[i]) {
                    changed.set(i);
                }
            }
            cells = latest;
        }
        // If a round has not finished, it goes on first. Starting again might never get to the last cells.
        if (now - nextRepeatNanos >= 0 && repeats.isEmpty()) {
            repeats.set(0, cells.length);
            nextRepeatNanos = now + REPEAT_INTERVAL_NANOS;
        }
        int sent = 0;
        while (sent < SENDS_PER_CALL) {
            int cell = changed.isEmpty() ? repeats.nextSetBit(0) : changed.nextSetBit(0);
            if (cell < 0 || !offer(cells[cell])) {
                break;
            }
            changed.clear(cell);
            repeats.clear(cell);
            sent++;
        }
        return sent;
    }

    private boolean offer(TierConfig config) {
        if (publication.tryClaim(TierConfigCodec.ENCODED_LENGTH, claim) <= 0) {
            return false;
        }
        codec.encode(config, claim.buffer(), claim.offset());
        claim.commit();
        return true;
    }
}
