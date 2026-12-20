package org.starquake.control;

import org.agrona.concurrent.EpochClock;
import org.starquake.config.ClientRecord;
import org.starquake.refdata.PairRegistry;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.ConcurrentLinkedQueue;

/**
 * Every client and what is set for it, by the rules of the {@link ConfigStore}: a change makes a new array with new
 * records in it and then swaps the arrays. So whoever reads has all of a change or none of it, and never waits for the
 * disk.
 *
 * <p>Changes do wait for it, each some milliseconds, and those that come meanwhile wait together: one write takes them
 * all. So the more there are, the fewer writes for each.
 */
final class ClientStore implements AutoCloseable {
    /** @param revision what the client has now */
    record Conflict(int id, long revision) {
    }

    /**
     * @param revision  what every changed client has now, if there are no conflicts
     * @param conflicts the clients that stood in the way. If there is one, nothing has changed
     */
    record Outcome(long revision, List<Conflict> conflicts) {
    }

    /** One call of {@link #change}. The lock guards everything in it. */
    private static final class Request {
        private final List<ClientRecord> changes;
        private Outcome outcome;
        private Exception failure;

        private Request(List<ClientRecord> changes) {
            this.changes = changes;
        }
    }

    private final EpochClock timeOfDay;
    private final ClientFiles files;
    /** Rising, and never changed, as no client is ever added or removed. */
    private final int[] ids;
    private final ConcurrentLinkedQueue<Request> waiting = new ConcurrentLinkedQueue<>();
    private volatile ClientRecord[] clients;
    private long newestRevision;

    private ClientStore(ClientRecord[] clients, long revision, EpochClock timeOfDay, ClientFiles files) {
        this.clients = clients;
        this.timeOfDay = timeOfDay;
        this.files = files;
        newestRevision = revision;
        ids = Arrays.stream(clients).mapToInt(client -> client.clientId).toArray();
    }

    /** @throws IOException if what was saved cannot be used, or the directory cannot be written to */
    static ClientStore open(Path stateDir, PairRegistry pairs, EpochClock timeOfDay) throws IOException {
        ClientFiles files = new ClientFiles(stateDir, pairs);
        List<ClientRecord> saved = files.load();
        ClientRecord[] clients = (saved.isEmpty() ? StartingClients.all() : saved).stream()
                .sorted(Comparator.comparingInt(client -> client.clientId)).toArray(ClientRecord[]::new);
        // All new, as for the tiers: an instance that is still running would ignore what is in a file that was repaired
        // or restored, if it came with a revision that it has already had.
        long last = Arrays.stream(clients).mapToLong(client -> client.revision).max().orElse(0);
        long revision = Math.max(last + 1, timeOfDay.time());
        for (ClientRecord client : clients) {
            client.revision = revision;
        }
        files.saveAll(clients);
        return new ClientStore(clients, revision, timeOfDay, files);
    }

    /** Every client, by rising id. Read only, also what is in it. A client that has changed is another object. */
    ClientRecord[] clients() {
        return clients;
    }

    /** Null if there is none. */
    ClientRecord client(int id) {
        int index = Arrays.binarySearch(ids, id);
        return index < 0 ? null : clients[index];
    }

    /**
     * Changes all of these clients, or none. Once this returns the change is saved, and {@link #clients} has it.
     *
     * @param changes checked already, each client known and there once. The revision of each is the one that its values
     *                were based on
     * @throws IOException if it could not be saved. Nothing has changed then
     */
    Outcome change(List<ClientRecord> changes) throws IOException {
        Request request = new Request(changes);
        waiting.add(request);
        synchronized (this) {
            if (request.outcome == null && request.failure == null) {
                // Nobody has taken it along while we waited for the lock. So now we do that for all who wait.
                takeAllThatWait();
            }
            if (request.failure != null) {
                throw new IOException(request.failure);
            }
            return request.outcome;
        }
    }

    private void takeAllThatWait() {
        List<Request> batch = new ArrayList<>();
        for (Request next = waiting.poll(); next != null; next = waiting.poll()) {
            batch.add(next);
        }
        ClientRecord[] before = clients;
        ClientRecord[] after = before.clone();
        long revision = newestRevision;
        List<ClientFiles.Taken> taken = new ArrayList<>();
        try {
            for (Request request : batch) {
                List<Conflict> conflicts = conflicts(request.changes, after);
                if (conflicts.isEmpty()) {
                    revision = Math.max(revision + 1, timeOfDay.time());
                    taken.add(apply(request.changes, after, revision));
                }
                request.outcome = new Outcome(conflicts.isEmpty() ? revision : 0, conflicts);
            }
            if (!taken.isEmpty()) {
                files.append(taken, before);
                clients = after;
                newestRevision = revision;
            }
        } catch (IOException | RuntimeException e) {
            // Also those with a conflict, which may be with one of these. They can ask again.
            batch.forEach(request -> request.failure = e);
        }
    }

    private List<Conflict> conflicts(List<ClientRecord> changes, ClientRecord[] now) {
        List<Conflict> conflicts = new ArrayList<>();
        for (ClientRecord change : changes) {
            long current = now[Arrays.binarySearch(ids, change.clientId)].revision;
            if (current != change.revision) {
                conflicts.add(new Conflict(change.clientId, current));
            }
        }
        return conflicts;
    }

    private ClientFiles.Taken apply(List<ClientRecord> changes, ClientRecord[] clients, long revision) {
        List<ClientRecord> old = new ArrayList<>();
        List<ClientRecord> changed = new ArrayList<>();
        for (ClientRecord change : changes) {
            ClientRecord next = new ClientRecord();
            next.copyFrom(change);
            next.revision = revision;
            int index = Arrays.binarySearch(ids, change.clientId);
            old.add(clients[index]);
            changed.add(next);
            clients[index] = next;
        }
        return new ClientFiles.Taken(Instant.ofEpochMilli(timeOfDay.time()).toString(), revision, old, changed);
    }

    /** Leaves everything in the list, so that whoever wants to repair it or copy it has one file to look at. */
    @Override
    public synchronized void close() throws IOException {
        if (files.hasChangesInLog()) {
            files.saveAll(clients);
        }
    }
}
