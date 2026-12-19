package org.starquake;

import java.io.IOException;
import java.net.DatagramSocket;

/** With a fixed port, two runs of the tests on one machine would be in each other's way. */
public final class FreePort {
    private FreePort() {
    }

    /** A UDP port that nobody used a moment ago. */
    public static int udp() {
        try (DatagramSocket socket = new DatagramSocket(0)) {
            return socket.getLocalPort();
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }
}
