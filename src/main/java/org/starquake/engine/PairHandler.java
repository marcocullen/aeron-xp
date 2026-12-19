package org.starquake.engine;

/** The consuming side of the {@link ConflatingRing}. */
@FunctionalInterface
public interface PairHandler {
    void onPairUpdated(int slot);
}
