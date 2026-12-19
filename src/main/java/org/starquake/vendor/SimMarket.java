package org.starquake.vendor;

import java.util.List;

/**
 * What the vendor streams. It stands for another firm, so it keeps lists of its own rather than read our registries. A
 * source is one LP's price for one pair, numbered from 0: all LPs of the first pair, then all of the second.
 */
final class SimMarket {
    static final List<SimPair> PAIRS = List.of(
            SimPair.of("EURUSD", 2, 300),
            SimPair.of("USDJPY", 3, 120),
            SimPair.of("GBPUSD", 4, 100),
            SimPair.of("AUDUSD", 3, 60),
            SimPair.of("USDCAD", 4, 50),
            SimPair.of("USDCHF", 4, 40),
            SimPair.of("NZDUSD", 4, 30),
            SimPair.of("EURJPY", 6, 40),
            SimPair.of("EURGBP", 5, 40),
            SimPair.of("GBPJPY", 9, 30),
            SimPair.of("EURCHF", 6, 25),
            SimPair.of("AUDJPY", 7, 20),
            SimPair.of("EURAUD", 9, 15),
            SimPair.of("EURCAD", 9, 15),
            SimPair.of("CADJPY", 7, 10),
            SimPair.of("CHFJPY", 8, 10),
            SimPair.of("NZDJPY", 8, 10),
            SimPair.of("AUDCAD", 8, 10),
            SimPair.of("AUDNZD", 9, 10),
            SimPair.of("GBPCHF", 10, 10),
            SimPair.of("GBPAUD", 12, 10),
            SimPair.of("GBPCAD", 12, 10),
            SimPair.of("EURNZD", 12, 10),
            SimPair.of("AUDCHF", 7, 5),
            SimPair.of("CADCHF", 7, 5),
            SimPair.of("NZDCHF", 8, 5),
            SimPair.of("NZDCAD", 9, 5),
            SimPair.of("GBPNZD", 15, 5));

    static final List<String> LP_CODES = List.of("LPAA", "LPBB", "LPCC", "LPDD", "LPEE");

    static final int SOURCES = PAIRS.size() * LP_CODES.size();

    private SimMarket() {
    }

    static int source(int pairIndex, int lpIndex) {
        return pairIndex * LP_CODES.size() + lpIndex;
    }

    static int pairIndex(int source) {
        return source / LP_CODES.size();
    }

    static int lpIndex(int source) {
        return source % LP_CODES.size();
    }
}
