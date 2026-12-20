package org.starquake;

import java.io.IOException;
import java.net.DatagramSocket;
import java.util.concurrent.ThreadLocalRandom;

/** With a fixed port, two runs of the tests on one machine would be in each other's way. */
public final class FreePort {
    private FreePort() {
    }

    /**
     * A UDP port that nobody used a moment ago. Below those that the system gives out by itself, on Linux from 32768 on:
     * some tests open theirs late, and by then any socket on the machine could have been given it.
     */
    public static int udp() {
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
}
