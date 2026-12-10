package com.bankrun.treasury.internal;

import com.bankrun.ledger.AccountType;
import com.bankrun.ledger.EntryKind;
import java.util.List;

/**
 * One journal entry the waterfall wants to post. Legs are signed (debit &gt; 0, credit &lt; 0), are never zero and
 * sum to 0. The full journal key is {@code prefix + keySuffix}.
 */
public record PlannedEntry(EntryKind kind, String keySuffix, List<Leg> legs) {

    /** A signed posting leg against the bank-level account of the given type. */
    public record Leg(AccountType account, long amountMinor) {
        public Leg {
            if (account == null) {
                throw new IllegalArgumentException("account is required");
            }
            if (amountMinor == 0) {
                throw new IllegalArgumentException("zero-amount leg");
            }
        }
    }

    public PlannedEntry {
        if (kind == null || keySuffix == null) {
            throw new IllegalArgumentException("kind and keySuffix are required");
        }
        legs = List.copyOf(legs);
        long sum = 0;
        for (Leg leg : legs) {
            sum = Math.addExact(sum, leg.amountMinor());
        }
        if (legs.size() < 2 || sum != 0) {
            throw new IllegalArgumentException("entry legs must be at least two and sum to 0");
        }
    }
}
