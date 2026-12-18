package org.starquake.vendor;

/**
 * A currency pair as the simulator quotes it. Prices are integers: {@code mantissa x 10^exponent}.
 *
 * @param openingMid   mid price mantissa at start
 * @param halfSpread   half spread of the smallest band, in the last decimal place
 */
public record SimPair(String symbol, int exponent, long openingMid, long halfSpread) {
}
