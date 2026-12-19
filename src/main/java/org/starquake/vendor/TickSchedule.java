package org.starquake.vendor;

import java.util.SplittableRandom;

/**
 * Which source ticks next. One round holds every source as often as its pair's weight, in a shuffled order, and is
 * played over and over. So the shares are exact, no source is ever forgotten, and choosing costs one array read.
 */
final class TickSchedule {
    private final int[] round;
    private int next;

    TickSchedule(SplittableRandom random) {
        int length = SimMarket.PAIRS.stream().mapToInt(SimPair::weight).sum() * SimMarket.LP_CODES.size();
        round = new int[length];
        int filled = 0;
        for (int source = 0; source < SimMarket.SOURCES; source++) {
            int weight = SimMarket.PAIRS.get(SimMarket.pairIndex(source)).weight();
            for (int i = 0; i < weight; i++) {
                round[filled++] = source;
            }
        }
        for (int i = length - 1; i > 0; i--) {
            int other = random.nextInt(i + 1);
            int source = round[i];
            round[i] = round[other];
            round[other] = source;
        }
    }

    int nextSource() {
        int source = round[next];
        next = next + 1 == round.length ? 0 : next + 1;
        return source;
    }

    int roundLength() {
        return round.length;
    }
}
