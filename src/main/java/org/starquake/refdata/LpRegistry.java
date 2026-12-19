package org.starquake.refdata;

import org.agrona.collections.Int2IntHashMap;

import java.util.List;

/** LP code to LP id, keyed by the four ASCII bytes packed into an {@code int}. Ids count from 1. */
public final class LpRegistry {
    public static final int UNKNOWN = -1;
    public static final int CODE_LENGTH = 4;
    public static final LpRegistry DEFAULT = new LpRegistry(List.of("LPAA", "LPBB", "LPCC", "LPDD", "LPEE"));

    private final Int2IntHashMap ids = new Int2IntHashMap(UNKNOWN);
    private final int maxLpId;

    public LpRegistry(List<String> codes) {
        for (int i = 0; i < codes.size(); i++) {
            ids.put(key(codes.get(i)), i + 1);
        }
        maxLpId = codes.size();
    }

    public int lpId(int key) {
        return ids.get(key);
    }

    /** Every id is between 1 and this, so a reader can reject one that is not. */
    public int maxLpId() {
        return maxLpId;
    }

    /** Appends one byte to a key: start from 0 and add the code's bytes in order. */
    public static int append(int key, byte next) {
        return (key << 8) | (next & 0xFF);
    }

    public static int key(String code) {
        if (code.length() != CODE_LENGTH) {
            throw new IllegalArgumentException("not a four letter LP code: " + code);
        }
        int key = 0;
        for (int i = 0; i < CODE_LENGTH; i++) {
            key = append(key, (byte) code.charAt(i));
        }
        return key;
    }
}
