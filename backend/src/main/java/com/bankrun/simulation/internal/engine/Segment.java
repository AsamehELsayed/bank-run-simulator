package com.bankrun.simulation.internal.engine;

/** Customer segment. Declaration order is part of determinism: {@link #code()} is the ordinal. */
public enum Segment {
    RETAIL,
    SME,
    CORPORATE;

    private static final Segment[] BY_CODE = values();

    /** Compact form used by the structure-of-arrays customer state. */
    public byte code() {
        return (byte) ordinal();
    }

    public static Segment fromCode(byte code) {
        return BY_CODE[code];
    }
}
