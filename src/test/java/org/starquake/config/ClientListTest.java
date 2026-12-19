package org.starquake.config;

import org.agrona.concurrent.UnsafeBuffer;
import org.junit.jupiter.api.Test;
import org.starquake.codec.DecodeResult;
import org.starquake.config.sbe.MessageHeaderEncoder;

import java.util.HashSet;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The digest of a list of clients, and the message that carries it. */
class ClientListTest {
    private final ClientListStateCodec codec = new ClientListStateCodec();
    private final UnsafeBuffer buffer = new UnsafeBuffer(new byte[128]);

    @Test
    void theOrderMakesNoDifferenceAndNorDoesTheWayThere() {
        ClientListDigest one = new ClientListDigest();
        ClientListDigest other = new ClientListDigest();
        for (int id = 1; id <= 5_000; id++) {
            one.onRecord(id, 0, 1_797_678_000_000L);
            other.onRecord(5_001 - id, 0, 42);
        }
        assertEquals(one.clientCount(), other.clientCount());
        assertNotEquals(one.value(), other.value());

        for (int id = 1; id <= 5_000; id++) {
            other.onRecord(id, 42, 1_797_678_000_000L);
        }
        assertEquals(5_000, other.clientCount());
        assertEquals(one.value(), other.value());
    }

    /** Neighbouring ids with neighbouring revisions are what it will see, so nothing there may cancel out. */
    @Test
    void smallDifferencesShow() {
        Set<Long> seen = new HashSet<>();
        for (int id = 1; id <= 200; id++) {
            for (long revision = 1; revision <= 200; revision++) {
                ClientListDigest digest = new ClientListDigest();
                digest.onRecord(id, 0, revision);
                assertTrue(seen.add(digest.value()));
            }
        }
        assertNotEquals(digestOf(1, 2), digestOf(2, 1), "two clients that swapped revisions");
        assertNotEquals(digestOf(1, 4), digestOf(2, 3));
    }

    private static long digestOf(long revisionOf1, long revisionOf2) {
        ClientListDigest digest = new ClientListDigest();
        digest.onRecord(1, 0, revisionOf1);
        digest.onRecord(2, 0, revisionOf2);
        return digest.value();
    }

    @Test
    void theStateRoundTripsAndComparesOnlyWhatIsInTheList() {
        ClientListState sent = state();
        codec.encode(sent, buffer, 16);
        ClientListState received = new ClientListState();
        assertEquals(DecodeResult.OK, codec.decode(buffer, 16, ClientListStateCodec.ENCODED_LENGTH, received));

        assertEquals(sent.instanceId, received.instanceId);
        assertEquals(sent.clientCount, received.clientCount);
        assertEquals(sent.digest, received.digest);
        assertTrue(received.ready);
        received.instanceId = ClientListState.CONTROL_SERVICE;
        received.ready = false;
        assertTrue(sent.hasSameClients(received));
        received.clientCount++;
        assertFalse(sent.hasSameClients(received));
        received.clientCount--;
        received.digest++;
        assertFalse(sent.hasSameClients(received));
    }

    @Test
    void rejectsBadMessages() {
        codec.encode(state(), buffer, 0);
        for (int length = 0; length < ClientListStateCodec.ENCODED_LENGTH; length++) {
            assertRejected(DecodeResult.TOO_SHORT, length);
        }
        new MessageHeaderEncoder().wrap(buffer, 0).templateId(2);
        assertRejected(DecodeResult.WRONG_TEMPLATE, buffer.capacity());
        new MessageHeaderEncoder().wrap(buffer, 0).schemaId(1);
        assertRejected(DecodeResult.WRONG_SCHEMA, buffer.capacity());
    }

    private void assertRejected(DecodeResult expected, int length) {
        ClientListState target = new ClientListState();
        assertEquals(expected, codec.decode(buffer, 0, length, target));
        assertEquals(0, target.clientCount);
    }

    private static ClientListState state() {
        ClientListState state = new ClientListState();
        state.instanceId = 2;
        state.clientCount = 5_000;
        state.digest = Long.MIN_VALUE + 1;
        state.ready = true;
        return state;
    }
}
