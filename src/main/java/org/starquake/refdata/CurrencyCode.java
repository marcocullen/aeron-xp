package org.starquake.refdata;

/** A currency as a number: its three capital letters, packed. So it needs no list of ids, and 0 is free to mean none. */
public final class CurrencyCode {
    public static final int NONE = 0;
    public static final int LENGTH = 3;

    private CurrencyCode() {
    }

    public static int of(String code) {
        if (code.length() != LENGTH) {
            throw new IllegalArgumentException("not a three letter currency: " + code);
        }
        int packed = 0;
        for (int i = 0; i < LENGTH; i++) {
            char letter = code.charAt(i);
            if (letter < 'A' || letter > 'Z') {
                throw new IllegalArgumentException("not a three letter currency: " + code);
            }
            packed = packed << 8 | letter;
        }
        return packed;
    }

    /** For people. Only for what {@link #of} returned. */
    public static String text(int packed) {
        return "" + (char) (packed >> 16 & 0xFF) + (char) (packed >> 8 & 0xFF) + (char) (packed & 0xFF);
    }
}
