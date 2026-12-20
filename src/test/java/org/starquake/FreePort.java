package org.starquake;

import org.starquake.runtime.FreePorts;

/** With a fixed port, two runs of the tests on one machine would be in each other's way. */
public final class FreePort {
    private FreePort() {
    }

    /** A UDP port that nobody uses, and that no other process that gets its ports here will take. */
    public static int udp() {
        return FreePorts.udp();
    }
}
