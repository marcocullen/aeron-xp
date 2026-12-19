package org.starquake.control;

import org.agrona.concurrent.EpochClock;
import org.starquake.config.TierConfig;
import org.starquake.refdata.ClientTier;
import org.starquake.refdata.PairRegistry;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * What is set for every pair and tier. A change makes a new array with new values in it and then swaps the arrays, so
 * whoever reads has all of a change or none of it, and never waits for the disk.
 */
final class ConfigStore {
    /** @param revision what the cell has now */
    record Conflict(String pair, int tier, long revision) {
    }

    /**
     * @param revision  what every changed cell has now, if there are no conflicts
     * @param conflicts the cells that stood in the way. If there is one, nothing has changed
     */
    record Outcome(long revision, List<Conflict> conflicts) {
    }

    private final PairRegistry pairs;
    private final EpochClock timeOfDay;
    private final ConfigFiles files;
    private volatile TierConfig[] cells;

    private ConfigStore(PairRegistry pairs, EpochClock timeOfDay, ConfigFiles files) {
        this.pairs = pairs;
        this.timeOfDay = timeOfDay;
        this.files = files;
    }

    /** @throws IOException if what was saved cannot be used, or the directory cannot be written to */
    static ConfigStore open(Path stateDir, PairRegistry pairs, EpochClock timeOfDay) throws IOException {
        ConfigStore store = new ConfigStore(pairs, timeOfDay, new ConfigFiles(stateDir, pairs));
        store.load();
        return store;
    }

    private void load() throws IOException {
        TierConfig[] loaded = new TierConfig[pairs.maxPairId() * ClientTier.COUNT];
        for (TierConfig saved : files.load()) {
            loaded[index(saved.pairId, saved.tierId)] = saved;
        }
        long revision = nextRevision(loaded);
        for (int pairId = 1; pairId <= pairs.maxPairId(); pairId++) {
            for (ClientTier tier : ClientTier.values()) {
                int index = index(pairId, tier.id);
                if (loaded[index] != null) {
                    // The file may have been repaired or restored. An instance that is still running would ignore the
                    // values in it if they came with a revision that it has already had.
                    loaded[index].revision = revision;
                } else {
                    // House, which is not saved, or a pair that is new since then.
                    loaded[index] = StartingConfigs.of(pairs, pairId, tier, revision);
                }
            }
        }
        // Nobody changed anything, so there is nothing for the audit. It does show at once if we cannot save.
        files.save(loaded, loaded, timeOfDay.time());
        cells = loaded;
    }

    /** Where a cell is in {@link #cells}. */
    static int index(int pairId, int tierId) {
        return (pairId - 1) * ClientTier.COUNT + tierId;
    }

    /** Every cell, by {@link #index}. Read only, also what is in it. A cell that has changed is another object. */
    TierConfig[] cells() {
        return cells;
    }

    /**
     * Changes all of these cells, or none. Once this returns the change is saved, and {@link #cells} has it.
     *
     * @param changes checked already, each cell once. The revision of each is the one that its values were based on
     * @throws IOException if it could not be saved. Nothing has changed then
     */
    synchronized Outcome change(List<TierConfig> changes) throws IOException {
        TierConfig[] before = cells;
        List<Conflict> conflicts = new ArrayList<>();
        for (TierConfig change : changes) {
            long current = before[index(change.pairId, change.tierId)].revision;
            if (current != change.revision) {
                conflicts.add(new Conflict(pairs.symbol(change.pairId), change.tierId, current));
            }
        }
        if (!conflicts.isEmpty()) {
            return new Outcome(0, conflicts);
        }
        TierConfig[] after = before.clone();
        long revision = nextRevision(before);
        for (TierConfig change : changes) {
            TierConfig changed = new TierConfig();
            changed.copyFrom(change);
            changed.revision = revision;
            after[index(change.pairId, change.tierId)] = changed;
        }
        files.save(before, after, timeOfDay.time());
        cells = after;
        return new Outcome(revision, List.of());
    }

    /**
     * The time of day, so that it is higher than any before even when the saved state is lost, or one more than the
     * last if the clock has not moved past that.
     */
    private long nextRevision(TierConfig[] cells) {
        long last = Arrays.stream(cells).filter(cell -> cell != null).mapToLong(cell -> cell.revision).max().orElse(0);
        return Math.max(last + 1, timeOfDay.time());
    }
}
