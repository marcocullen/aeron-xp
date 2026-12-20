package org.starquake.runtime;

import java.io.IOException;
import java.net.DatagramSocket;
import java.util.concurrent.ThreadLocalRandom;

/**
 * UDP ports for streams that only live as long as a test or a trial. Between looking whether a port is free and opening
 * it, another process could take it. So each process has a hundred ports to itself. It holds the first of them for as
 * long as it lives, and so the next process takes another hundred.
 */
public final class FreePorts {
    /** All are below those that the system gives out by itself, on Linux from 32768 on. */
    private static final int FIRST = 15_000;
    private static final int HUNDREDS = 170;
    private static final DatagramSocket OURS = takeAHundred();
    private static int given;

    private FreePorts() {
    }

    /** @return one that nobody uses, and that this has not returned for the last 99 calls unless others were taken */
    public static synchronized int udp() {
        for (int attempt = 1; attempt < 100; attempt++) {
            int port = OURS.getLocalPort() + 1 + given++ % 99;
            try (DatagramSocket socket = new DatagramSocket(port)) {
                return socket.getLocalPort();
            } catch (IOException e) {
                // A program that does not know of this has it. Try another.
            }
        }
        throw new IllegalStateException("no free port");
    }

    private static DatagramSocket takeAHundred() {
        int start = ThreadLocalRandom.current().nextInt(HUNDREDS);
        for (int i = 0; i < HUNDREDS; i++) {
            try {
                return new DatagramSocket(FIRST + (start + i) % HUNDREDS * 100);
            } catch (IOException e) {
                // Another process has these.
            }
        }
        throw new IllegalStateException("no hundred ports are free");
    }
}
