package org.starquake.control;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.UncheckedIOException;
import java.util.HexFormat;
import java.util.List;

/**
 * The message once a second: what is set, and who has it. Its shape is that of {@code events} in
 * {@code dashboard/sample-clients.json}.
 *
 * @param revision of the newest change
 */
record ClientEvent(long time, int clientCount, String digest, long revision, List<Instance> instances) {
    private static final ObjectMapper JSON = new ObjectMapper();

    /**
     * @param revision it has every change up to this one. Null if we do not know of any
     * @param live     everything that is set is in use there, as far as we have heard in the last seconds
     */
    record Instance(int instance, int clientCount, String digest, Long revision, boolean ready, boolean live,
                    long ageMillis) {
    }

    /** As text, because JavaScript would round such a number. */
    static String hex(long digest) {
        return HexFormat.of().toHexDigits(digest);
    }

    String json() {
        try {
            return JSON.writeValueAsString(this);
        } catch (JsonProcessingException e) {
            throw new UncheckedIOException(e);
        }
    }
}
