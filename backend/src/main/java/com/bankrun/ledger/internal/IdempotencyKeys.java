package com.bankrun.ledger.internal;

import com.bankrun.ledger.InvalidIdempotencyKeyException;

/** Client idempotency key rule shared by every service: 1..255 printable ASCII characters (0x21-0x7E). */
final class IdempotencyKeys {

    /** Client keys are 1..255 (PLAN); a prefixed journal key still fits NewEntry.MAX_KEY_LENGTH (300). */
    static final int MAX_KEY_LENGTH = 255;

    private IdempotencyKeys() {
    }

    static void validate(String key) {
        if (key == null || key.isEmpty() || key.length() > MAX_KEY_LENGTH) {
            throw new InvalidIdempotencyKeyException("must be 1.." + MAX_KEY_LENGTH + " characters");
        }
        for (int i = 0; i < key.length(); i++) {
            char c = key.charAt(i);
            if (c < 0x21 || c > 0x7E) {
                throw new InvalidIdempotencyKeyException("must be printable ASCII (0x21-0x7E)");
            }
        }
    }
}
