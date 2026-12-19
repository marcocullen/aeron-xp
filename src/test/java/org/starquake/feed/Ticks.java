package org.starquake.feed;

import org.agrona.MutableDirectBuffer;
import org.starquake.vendor.sbe.MessageHeaderEncoder;
import org.starquake.vendor.sbe.VendorTickEncoder;

/** Builds vendor ticks for tests. Band i has size (i + 1) million and prices one step either side of the last. */
final class Ticks {
    long sequence = 5;
    String symbol = "EURUSD";
    String lp = "LPBB";
    int exponent = -5;
    long bid = 108_498;
    long ask = 108_502;
    int bands = 2;

    int encode(MutableDirectBuffer buffer) {
        VendorTickEncoder tick = new VendorTickEncoder();
        tick.wrapAndApplyHeader(buffer, 0, new MessageHeaderEncoder())
                .sequence(sequence)
                .sendTimeNanos(123_456)
                .symbol(symbol)
                .lpCode(lp)
                .exponent((byte) exponent);
        VendorTickEncoder.BandsEncoder encoder = tick.bandsCount(bands);
        for (int i = 0; i < bands; i++) {
            encoder.next().size(1_000_000L * (i + 1)).bidMantissa(bid - i).askMantissa(ask + i);
        }
        return MessageHeaderEncoder.ENCODED_LENGTH + tick.encodedLength();
    }
}
