package org.starquake.feed;

import org.agrona.MutableDirectBuffer;
import org.starquake.vendor.sbe.MessageHeaderEncoder;
import org.starquake.vendor.sbe.VendorTickEncoder;

/** Builds vendor ticks for tests. Band i has size (i + 1) x {@link #sizeStep} and prices one step either side of the last. */
public final class Ticks {
    public long sequence = 5;
    public String symbol = "EURUSD";
    public String lp = "LPBB";
    public int exponent = -5;
    public long bid = 108_498;
    public long ask = 108_502;
    public int bands = 2;
    public long sizeStep = 1_000_000;

    public int encode(MutableDirectBuffer buffer) {
        VendorTickEncoder tick = new VendorTickEncoder();
        tick.wrapAndApplyHeader(buffer, 0, new MessageHeaderEncoder())
                .sequence(sequence)
                .sendTimeNanos(123_456)
                .symbol(symbol)
                .lpCode(lp)
                .exponent((byte) exponent);
        VendorTickEncoder.BandsEncoder encoder = tick.bandsCount(bands);
        for (int i = 0; i < bands; i++) {
            encoder.next().size(sizeStep * (i + 1)).bidMantissa(bid - i).askMantissa(ask + i);
        }
        return MessageHeaderEncoder.ENCODED_LENGTH + tick.encodedLength();
    }
}
