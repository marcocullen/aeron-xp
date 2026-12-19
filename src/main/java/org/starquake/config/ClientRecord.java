package org.starquake.config;

import org.starquake.refdata.ClientTier;

import java.nio.charset.StandardCharsets;

/**
 * One client: who it is, its tier, and everything the desk has set for it. Always complete. Mutable and pre-allocated,
 * with room for a setting for every pair, so a change never allocates.
 */
public final class ClientRecord {
    /** Pair ids go from 1 up to this. */
    public static final int MAX_PAIRS = 28;
    public static final int MAX_NAME_BYTES = 64;
    public static final int MAX_REQUESTS_PER_SECOND = 10_000;

    /** Above 0. */
    public int clientId;
    /** {@link ClientTier#id}, never House. */
    public int tierId;
    /** Higher is newer. */
    public long revision;
    /** For the client, over all pairs. */
    public int maxRequestsPerSecond;

    /** For every pair that has no setting of its own. */
    public final Overlay general = new Overlay();
    private final Overlay[] ofPair = new Overlay[MAX_PAIRS + 1];
    private final boolean[] hasOwn = new boolean[MAX_PAIRS + 1];

    private final byte[] name = new byte[MAX_NAME_BYTES];
    private int nameLength;

    public ClientRecord() {
        for (int pairId = 1; pairId <= MAX_PAIRS; pairId++) {
            ofPair[pairId] = new Overlay();
        }
    }

    /** What counts for this pair: its own setting, which replaces the general one completely, or the general one. */
    public Overlay overlay(int pairId) {
        return hasOwn[pairId] ? ofPair[pairId] : general;
    }

    public boolean hasOwn(int pairId) {
        return hasOwn[pairId];
    }

    /** Gives the pair a setting of its own, if it has none, and returns it. The caller sets all of it. */
    public Overlay own(int pairId) {
        hasOwn[pairId] = true;
        return ofPair[pairId];
    }

    /** From now on the general setting counts for this pair. */
    public void removeOwn(int pairId) {
        hasOwn[pairId] = false;
    }

    public void removeAllOwn() {
        for (int pairId = 1; pairId <= MAX_PAIRS; pairId++) {
            hasOwn[pairId] = false;
        }
    }

    /** For people. Allocates. */
    public String name() {
        return new String(name, 0, nameLength, StandardCharsets.UTF_8);
    }

    /** @throws IllegalArgumentException if it is longer than {@link #MAX_NAME_BYTES} in UTF-8 */
    public void name(String text) {
        byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
        if (bytes.length > MAX_NAME_BYTES) {
            throw new IllegalArgumentException("name too long: " + text);
        }
        System.arraycopy(bytes, 0, name, 0, bytes.length);
        nameLength = bytes.length;
    }

    // For the codec: as bytes, so that a known client's record is read without allocating.
    byte[] nameBytes() {
        return name;
    }

    int nameLength() {
        return nameLength;
    }

    void nameLength(int length) {
        nameLength = length;
    }

    public void copyFrom(ClientRecord other) {
        clientId = other.clientId;
        tierId = other.tierId;
        revision = other.revision;
        maxRequestsPerSecond = other.maxRequestsPerSecond;
        general.copyFrom(other.general);
        for (int pairId = 1; pairId <= MAX_PAIRS; pairId++) {
            hasOwn[pairId] = other.hasOwn[pairId];
            if (hasOwn[pairId]) {
                ofPair[pairId].copyFrom(other.ofPair[pairId]);
            }
        }
        System.arraycopy(other.name, 0, name, 0, other.nameLength);
        nameLength = other.nameLength;
    }

    /** The first value outside its limits, the general setting before those of the pairs. */
    public OverlayProblem check() {
        if (clientId <= 0) {
            return OverlayProblem.CLIENT_ID;
        }
        if (!ClientTier.isKnown(tierId) || tierId == ClientTier.HOUSE.id) {
            return OverlayProblem.TIER;
        }
        if (revision <= 0) {
            return OverlayProblem.REVISION;
        }
        if (maxRequestsPerSecond < 1 || maxRequestsPerSecond > MAX_REQUESTS_PER_SECOND) {
            return OverlayProblem.RATE;
        }
        OverlayProblem problem = general.check();
        for (int pairId = 1; pairId <= MAX_PAIRS && problem == OverlayProblem.NONE; pairId++) {
            if (hasOwn[pairId]) {
                problem = ofPair[pairId].check();
            }
        }
        return problem;
    }
}
