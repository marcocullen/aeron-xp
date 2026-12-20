package org.starquake.control;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.starquake.config.TierConfig;
import org.starquake.refdata.ClientTier;
import org.starquake.refdata.PairRegistry;

import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

/**
 * The state directory. {@code config.json} is what is set now, all tiers but House. {@code audit.jsonl} has a line for
 * every cell ever changed, oldest first.
 */
final class ConfigFiles {
    /** A revision must survive JavaScript, whose whole numbers are exact up to here. */
    static final long MAX_REVISION = 1L << 53;
    private static final ObjectMapper JSON = new ObjectMapper();

    private record Saved(List<SavedCell> cells) {
    }

    private record SavedCell(String pair, int tier, long revision, ConfigValues config) {
    }

    private record AuditLine(String time, String pair, int tier,
                             @JsonProperty("old") ConfigValues before,
                             @JsonProperty("new") ConfigValues after) {
    }

    private final Path state;
    private final Path unfinished;
    private final Path audit;
    private final PairRegistry pairs;

    ConfigFiles(Path directory, PairRegistry pairs) throws IOException {
        Files.createDirectories(directory);
        state = directory.resolve("config.json");
        unfinished = directory.resolve("config.json.tmp");
        audit = directory.resolve("audit.jsonl");
        this.pairs = pairs;
    }

    /**
     * @return all tiers but House of every pair there was when it was saved. Empty if nothing was
     * @throws IOException if the file cannot be trusted. It holds prices people agreed on, so it is not for us to
     *        replace it
     */
    List<TierConfig> load() throws IOException {
        if (!Files.exists(state)) {
            return List.of();
        }
        CellReader reader = new CellReader(pairs, "cells", "revision");
        List<TierConfig> cells = reader.read(Files.readAllBytes(state));
        if (!reader.problems().isEmpty()) {
            Problem first = reader.problems().getFirst();
            throw damaged((first.pair() == null ? "" : first.pair() + " ")
                    + (first.tier() == null ? "" : "tier " + first.tier() + " ")
                    + (first.field() == null ? "" : first.field() + ": ") + first.text());
        }
        int[] tiersOfPair = new int[pairs.maxPairId() + 1];
        for (TierConfig cell : cells) {
            tiersOfPair[cell.pairId]++;
            if (cell.revision < 1 || cell.revision > MAX_REVISION) {
                throw damaged(pairs.symbol(cell.pairId) + " tier " + cell.tierId + " revision: " + cell.revision);
            }
        }
        for (int pairId = 1; pairId < tiersOfPair.length; pairId++) {
            if (tiersOfPair[pairId] != 0 && tiersOfPair[pairId] != ClientTier.COUNT - 1) {
                throw damaged(pairs.symbol(pairId) + " lacks a tier");
            }
        }
        return cells;
    }

    private IOException damaged(String why) {
        return new IOException("Cannot use the saved settings in " + state + ". " + why
                + ". Repair the file, or move it away to start with the standard settings.");
    }

    /**
     * Saves everything, and adds to the audit what is different. When this returns, both are on disk, as far as the
     * system can promise that. When it throws, neither has changed.
     */
    void save(TierConfig[] before, TierConfig[] after, long timeMillis) throws IOException {
        // A crash while writing must not damage the good file, so the new one is complete before it takes its place.
        try (RandomAccessFile file = new RandomAccessFile(unfinished.toFile(), "rw")) {
            file.setLength(0);
            write(file, stateText(after));
        }
        try (RandomAccessFile file = new RandomAccessFile(audit.toFile(), "rw")) {
            long end = file.length();
            try {
                goToNewLine(file);
                write(file, auditText(before, after, timeMillis));
                Files.move(unfinished, state, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (IOException e) {
                file.setLength(end);
                throw e;
            }
        }
        syncDirectoryOf(state);
    }

    /** Without this, a power cut could still bring back the file that was replaced. */
    static void syncDirectoryOf(Path file) {
        try (FileChannel directory = FileChannel.open(file.toAbsolutePath().getParent(), StandardOpenOption.READ)) {
            directory.force(true);
        } catch (IOException e) {
            // Not every system can do this. The new file is in place either way, so the change has been made.
            System.err.println("Could not sync the state directory: " + e);
        }
    }

    private String stateText(TierConfig[] cells) throws JsonProcessingException {
        List<SavedCell> saved = new ArrayList<>();
        for (TierConfig cell : cells) {
            if (cell.tierId != ClientTier.HOUSE.id) {
                saved.add(new SavedCell(pairs.symbol(cell.pairId), cell.tierId, cell.revision,
                        ConfigValues.withoutRevision(cell)));
            }
        }
        return JSON.writerWithDefaultPrettyPrinter().writeValueAsString(new Saved(saved)) + "\n";
    }

    private String auditText(TierConfig[] before, TierConfig[] after, long timeMillis) throws JsonProcessingException {
        String time = Instant.ofEpochMilli(timeMillis).toString();
        StringBuilder lines = new StringBuilder();
        for (int i = 0; i < after.length; i++) {
            if (after[i] != before[i]) {
                lines.append(JSON.writeValueAsString(new AuditLine(time, pairs.symbol(after[i].pairId), after[i].tierId,
                        ConfigValues.of(before[i]), ConfigValues.of(after[i])))).append('\n');
            }
        }
        return lines.toString();
    }

    /** At the end of the file. */
    static void goToNewLine(RandomAccessFile file) throws IOException {
        long end = file.length();
        if (end > 0) {
            file.seek(end - 1);
            if (file.read() != '\n') {
                // A crash cut the last line short. It must not spoil the next one too.
                file.write('\n');
            }
        }
    }

    /** Not with a FileChannel: the web server interrupts its threads when it stops, which would close one half way. */
    static void write(RandomAccessFile file, String text) throws IOException {
        file.write(text.getBytes(StandardCharsets.UTF_8));
        file.getFD().sync();
    }
}
