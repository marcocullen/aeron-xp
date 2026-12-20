package org.starquake.control;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.starquake.config.ClientRecord;
import org.starquake.refdata.PairRegistry;

import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * The clients in the state directory. {@code clients.json} is the whole list, as it was when the service last started
 * or stopped. {@code clients-changes.jsonl} has a line for every request taken since, so that a change writes only
 * itself. Together they are what is set now. {@code clients-audit.jsonl} has a line for every client ever changed,
 * oldest first.
 *
 * <p>Waiting for the disk is nearly all that a change costs, so it waits once: for the changes. The audit can be made
 * good from those, which {@link #load} does after a power cut.
 */
final class ClientFiles {
    /** Then the changes are folded into the list, which takes some 50 ms. */
    private static final long MAX_LOG_BYTES = 16L * 1024 * 1024;
    /** More than goes with that many changes, so it is enough to look here for what the audit has. */
    private static final long AUDIT_TAIL_BYTES = 8 * MAX_LOG_BYTES;
    private static final ObjectMapper JSON = new ObjectMapper();

    /**
     * A request that is taken.
     *
     * @param before what the clients were
     * @param after  the same clients, with their new revision
     */
    record Taken(String time, long revision, List<ClientRecord> before, List<ClientRecord> after) {
    }

    private record LogLine(String time, long revision, List<LogChange> changes) {
    }

    /** In the form of a request, so that it is read and checked as one. */
    private record LogChange(int id, long basedOnRevision, ClientValues client) {
    }

    private record AuditLine(String time, int id, String name, @JsonProperty("old") ClientValues before,
                             @JsonProperty("new") ClientValues after) {
    }

    private final Path list;
    private final Path unfinished;
    private final Path log;
    private final Path audit;
    private final PairRegistry pairs;
    /** The length of the log, as far as it counts. */
    private long logEnd;

    ClientFiles(Path directory, PairRegistry pairs) throws IOException {
        Files.createDirectories(directory);
        list = directory.resolve("clients.json");
        unfinished = directory.resolve("clients.json.tmp");
        log = directory.resolve("clients-changes.jsonl");
        audit = directory.resolve("clients-audit.jsonl");
        this.pairs = pairs;
    }

    /**
     * Call {@link #saveAll} before any {@link #append}.
     *
     * @return every client. Empty if nothing was saved
     * @throws IOException if a file cannot be trusted. It is not for us to replace it
     */
    List<ClientRecord> load() throws IOException {
        if (!Files.exists(list)) {
            if (Files.exists(log) && Files.size(log) > 0) {
                throw damaged(log, "It has changes to a " + list.getFileName() + " that is not there");
            }
            return List.of();
        }
        ClientReader reader = new ClientReader(pairs);
        List<ClientRecord> clients = reader.saved(Files.readAllBytes(list));
        if (!reader.problems().isEmpty()) {
            throw damaged(list, describe(reader.problems().getFirst()));
        }
        return Files.exists(log) ? withChanges(clients) : clients;
    }

    private List<ClientRecord> withChanges(List<ClientRecord> clients) throws IOException {
        Map<Integer, ClientRecord> byId = new HashMap<>();
        long newest = 0;
        for (ClientRecord client : clients) {
            byId.put(client.clientId, client);
            newest = Math.max(newest, client.revision);
        }
        List<Taken> missed = new ArrayList<>();
        byte[] text = Files.readAllBytes(log);
        int start = 0;
        // What follows the last line end was cut short by a crash, so nobody was told that it was taken.
        for (int end = 0; end < text.length; end++) {
            if (text[end] != '\n') {
                continue;
            }
            ClientReader reader = new ClientReader(pairs);
            ClientReader.Logged line = reader.logged(Arrays.copyOfRange(text, start, end), byId::get);
            start = end + 1;
            if (!reader.problems().isEmpty()) {
                throw damaged(log, describe(reader.problems().getFirst()));
            }
            if (line.revision() <= newest) {
                // The service stopped after it had folded this into the list, and before it had emptied the log.
                continue;
            }
            List<ClientRecord> before = new ArrayList<>();
            for (ClientRecord change : line.changes()) {
                ClientRecord old = byId.get(change.clientId);
                if (old.revision != change.revision) {
                    throw damaged(log, "Client " + change.clientId + " was changed from revision " + change.revision
                            + ", but " + list.getFileName() + " has " + old.revision
                            + ", so the two are not from the same time");
                }
                before.add(old);
                change.revision = line.revision();
                byId.put(change.clientId, change);
            }
            newest = line.revision();
            missed.add(new Taken(line.time(), line.revision(), before, line.changes()));
        }
        auditWhatIsMissing(missed);
        return new ArrayList<>(byId.values());
    }

    private static String describe(ClientProblem problem) {
        return (problem.client() == null ? "" : "Client " + problem.client() + " ")
                + (problem.pair() == null ? "" : problem.pair() + " ")
                + (problem.field() == null ? "" : problem.field() + ": ") + problem.text();
    }

    private static IOException damaged(Path file, String why) {
        return new IOException("Cannot use the saved clients in " + file + ". " + why
                + ". Repair it, or move the files of the clients away to start with the standard ones.");
    }

    /** The audit does not wait for the disk, so a power cut can take its last lines. */
    private void auditWhatIsMissing(List<Taken> taken) throws IOException {
        if (taken.isEmpty()) {
            return;
        }
        Set<List<Long>> there = new HashSet<>();
        try (RandomAccessFile file = new RandomAccessFile(audit.toFile(), "rw")) {
            byte[] tail = new byte[(int) Math.min(AUDIT_TAIL_BYTES, file.length())];
            file.seek(file.length() - tail.length);
            file.readFully(tail);
            new String(tail, StandardCharsets.UTF_8).lines().forEach(line -> {
                try {
                    JsonNode node = JSON.readTree(line);
                    there.add(List.of(node.path("id").longValue(), node.path("new").path("revision").longValue()));
                } catch (JsonProcessingException e) {
                    // Cut short, so it does not count.
                }
            });
            StringBuilder lines = new StringBuilder();
            for (Taken each : taken) {
                for (int i = 0; i < each.after().size(); i++) {
                    if (!there.contains(List.of((long) each.after().get(i).clientId, each.revision()))) {
                        addAuditLine(each, i, lines);
                    }
                }
            }
            ConfigFiles.goToNewLine(file);
            ConfigFiles.write(file, lines.toString());
        }
    }

    /** Saves the whole list, after which the log starts anew. */
    void saveAll(ClientRecord[] clients) throws IOException {
        try (RandomAccessFile file = new RandomAccessFile(unfinished.toFile(), "rw")) {
            file.setLength(0);
            ConfigFiles.write(file, listText(clients));
        }
        try (RandomAccessFile file = new RandomAccessFile(audit.toFile(), "rw")) {
            // Until now the log could make it good.
            file.getFD().sync();
        }
        Files.move(unfinished, list, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        // The changes may only go once the list that has them is sure to stay.
        ConfigFiles.syncDirectoryOf(list);
        try (RandomAccessFile file = new RandomAccessFile(log.toFile(), "rw")) {
            file.setLength(0);
            file.getFD().sync();
        }
        ConfigFiles.syncDirectoryOf(log);
        logEnd = 0;
    }

    /**
     * Saves these requests, all of them or none. When this returns they are on disk, as far as the system can promise
     * that.
     *
     * @param before every client, as it was before all of them
     */
    void append(List<Taken> requests, ClientRecord[] before) throws IOException {
        if (logEnd > MAX_LOG_BYTES || !Files.exists(log) || Files.size(log) != logEnd) {
            // It is long, or not as we left it: an earlier attempt went wrong half way, or somebody has touched it.
            saveAll(before);
        }
        StringBuilder logLines = new StringBuilder();
        StringBuilder auditLines = new StringBuilder();
        for (Taken each : requests) {
            List<LogChange> changes = new ArrayList<>();
            for (int i = 0; i < each.after().size(); i++) {
                ClientRecord after = each.after().get(i);
                changes.add(new LogChange(after.clientId, each.before().get(i).revision,
                        ClientValues.withoutRevision(after, pairs)));
                addAuditLine(each, i, auditLines);
            }
            logLines.append(JSON.writeValueAsString(new LogLine(each.time(), each.revision(), changes))).append('\n');
        }
        try (RandomAccessFile auditFile = new RandomAccessFile(audit.toFile(), "rw");
             RandomAccessFile logFile = new RandomAccessFile(log.toFile(), "rw")) {
            long auditEnd = auditFile.length();
            try {
                // The log first. After a crash between the two it can make the audit good, and not the other way round.
                logFile.seek(logEnd);
                ConfigFiles.write(logFile, logLines.toString());
                ConfigFiles.goToNewLine(auditFile);
                auditFile.write(auditLines.toString().getBytes(StandardCharsets.UTF_8));
                logEnd = logFile.length();
            } catch (IOException e) {
                // It will be refused, so it must not be there after a power cut either.
                logFile.setLength(logEnd);
                logFile.getFD().sync();
                auditFile.setLength(auditEnd);
                throw e;
            }
        }
    }

    boolean hasChangesInLog() {
        return logEnd > 0;
    }

    private void addAuditLine(Taken request, int index, StringBuilder lines) throws JsonProcessingException {
        ClientRecord after = request.after().get(index);
        lines.append(JSON.writeValueAsString(new AuditLine(request.time(), after.clientId, after.name(),
                ClientValues.set(request.before().get(index), pairs), ClientValues.set(after, pairs)))).append('\n');
    }

    /** A line for each client, so that a person can find one. */
    private String listText(ClientRecord[] clients) throws JsonProcessingException {
        StringBuilder text = new StringBuilder("{\"clients\":[\n");
        for (int i = 0; i < clients.length; i++) {
            text.append(JSON.writeValueAsString(ClientValues.of(clients[i], pairs)))
                    .append(i < clients.length - 1 ? ",\n" : "\n");
        }
        return text.append("]}\n").toString();
    }
}
