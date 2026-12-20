package org.starquake.codec;

/** Why a codec accepted or rejected a message. */
public enum DecodeResult {
    OK,
    TOO_SHORT,
    WRONG_SCHEMA,
    WRONG_TEMPLATE,
    BAD_INSTRUMENT_TYPE,
    TOO_MANY_LEVELS,
    /** A pair that does not exist, or the same one twice, in a message with one entry for each pair. */
    BAD_PAIR,
    NAME_TOO_LONG
}
