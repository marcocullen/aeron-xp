package org.starquake;

import io.aeron.Aeron;
import io.aeron.Publication;
import io.aeron.Subscription;
import io.aeron.driver.MediaDriver;
import io.aeron.driver.ThreadingMode;
import org.agrona.concurrent.UnsafeBuffer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Proves the toolchain (JDK + Aeron + Agrona + JVM flags) works end to end:
 * one message through an embedded Media Driver over IPC (shared memory, no network).
 */
class AeronIpcSmokeTest {
    private static final String CHANNEL = "aeron:ipc";
    private static final int STREAM_ID = 1;

    @Test
    @Timeout(10)
    void publishesAndReceivesOverIpc() {
        MediaDriver.Context driverContext = new MediaDriver.Context()
                .aeronDirectoryName(io.aeron.CommonContext.generateRandomDirName())
                .threadingMode(ThreadingMode.SHARED)
                .dirDeleteOnShutdown(true);

        try (MediaDriver driver = MediaDriver.launch(driverContext);
             Aeron aeron = Aeron.connect(new Aeron.Context().aeronDirectoryName(driver.aeronDirectoryName()));
             Subscription subscription = aeron.addSubscription(CHANNEL, STREAM_ID);
             Publication publication = aeron.addPublication(CHANNEL, STREAM_ID)) {

            UnsafeBuffer message = new UnsafeBuffer(new byte[Long.BYTES]);
            message.putLong(0, 42L);
            while (publication.offer(message) < 0) {
                Thread.onSpinWait();
            }

            long[] received = new long[1];
            while (subscription.poll((buffer, offset, length, header) -> received[0] = buffer.getLong(offset), 1) == 0) {
                Thread.onSpinWait();
            }

            assertEquals(42L, received[0]);
        }
    }
}
