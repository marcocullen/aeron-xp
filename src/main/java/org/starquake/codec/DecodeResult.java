package org.starquake.codec;

/** Why a codec accepted or rejected a message. */
public enum DecodeResult {
    OK,
    TOO_SHORT,
    WRONG_SCHEMA,
    WRONG_TEMPLATE,
    BAD_INSTRUMENT_TYPE,
    TOO_MANY_LEVELS
}
