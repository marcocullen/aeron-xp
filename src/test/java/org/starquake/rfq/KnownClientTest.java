package org.starquake.rfq;

import org.agrona.concurrent.UnsafeBuffer;
import org.agrona.concurrent.ringbuffer.OneToOneRingBuffer;
import org.agrona.concurrent.ringbuffer.RingBufferDescriptor;
import org.junit.jupiter.api.Test;
import org.starquake.config.ClientRecord;
import org.starquake.config.ClientRecordCodec;

import java.nio.ByteBuffer;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.starquake.rfq.Boards.GOLD;

/** The allowance of one client, and the book that holds them all. */
class KnownClientTest {
    private static final long SECOND = TimeUnit.SECONDS.toNanos(1);

    private final KnownClient client = new KnownClient(record(7, 10), 0);

    @Test
    void aRaisedRateCountsOnlyFromTheChangeOn() {
        assertEquals(10, taken(0));
        long changed = 9 * SECOND / 10;
        client.change(record(7, 1_000), changed);
        assertEquals(9, taken(changed), "what it had earned at the old rate");
        assertEquals(10, taken(changed + SECOND / 100));
    }

    @Test
    void aRaisedRateDoesNotFillAClientThatWasIdle() {
        client.change(record(7, 1_000), 60 * SECOND);
        assertEquals(10, taken(60 * SECOND));
    }

    @Test
    void aLoweredRateLowersWhatIsLeft() {
        client.change(record(7, 3), 0);
        client.change(record(7, 1_000), 0);
        assertEquals(3, taken(0), "also if it is raised again before anything is asked");
    }

    /** At this rate, so long a time would overflow if it were multiplied as it is. */
    @Test
    void isFullAndNoMoreAfterManyDays() {
        client.change(record(7, 10_000), 0);
        for (int days : new int[]{12, 100, 1_000}) {
            assertEquals(10_000, taken(TimeUnit.DAYS.toNanos(days)));
        }
    }

    @Test
    void theBookTakesABoundedNumberOfChangesAtOnce() {
        OneToOneRingBuffer ring = new OneToOneRingBuffer(new UnsafeBuffer(
                ByteBuffer.allocateDirect(64 * 1024 + RingBufferDescriptor.TRAILER_LENGTH)));
        UnsafeBuffer message = new UnsafeBuffer(new byte[ClientRecordCodec.MAX_ENCODED_LENGTH]);
        for (int id = 1; id <= ClientBook.CHANGES_PER_CALL + 1; id++) {
            ring.write(ClientBook.RECORD, message, 0, new ClientRecordCodec().encode(record(id, 10), message, 0));
        }
        ClientBook book = new ClientBook(ring);

        assertEquals(ClientBook.CHANGES_PER_CALL, book.applyChanges(0));
        assertNull(book.get(ClientBook.CHANGES_PER_CALL + 1));
        assertEquals(1, book.applyChanges(0));
        assertNotNull(book.get(ClientBook.CHANGES_PER_CALL + 1));
    }

    private int taken(long now) {
        int count = 0;
        while (client.take(now)) {
            count++;
        }
        return count;
    }

    private static ClientRecord record(int id, int rate) {
        ClientRecord record = Boards.client(GOLD);
        record.clientId = id;
        record.maxRequestsPerSecond = rate;
        return record;
    }
}
