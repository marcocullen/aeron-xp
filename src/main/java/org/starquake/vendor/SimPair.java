package org.starquake.vendor;

/**
 * A currency pair as the simulator quotes it. A price is a whole number of ticks: {@code mantissa x 10^exponent}.
 *
 * @param halfSpread half spread of the smallest band, in ticks, of the LP that is tightest in this pair
 * @param weight     its share of the traffic, against the weights of the other pairs
 */
record SimPair(String symbol, SimCurrency base, SimCurrency quote, int exponent, int halfSpread, int weight) {
    static SimPair of(String symbol, int halfSpread, int weight) {
        SimCurrency quote = SimCurrency.valueOf(symbol.substring(3));
        return new SimPair(symbol, SimCurrency.valueOf(symbol.substring(0, 3)), quote,
                quote == SimCurrency.JPY ? -3 : -5, halfSpread, weight);
    }
}
