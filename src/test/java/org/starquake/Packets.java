package org.starquake;

import io.aeron.driver.Configuration;
import io.aeron.protocol.DataHeaderFlyweight;

/** What Aeron sends without cutting it in pieces, with the packet size that all our drivers use. */
public final class Packets {
    public static final int MAX_PAYLOAD = Configuration.MTU_LENGTH_DEFAULT - DataHeaderFlyweight.HEADER_LENGTH;

    private Packets() {
    }
}
