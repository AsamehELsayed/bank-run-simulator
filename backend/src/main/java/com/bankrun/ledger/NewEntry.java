package com.bankrun.ledger;

import com.bankrun.common.Money;
import java.util.Currency;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;

/**
 * A balanced journal entry to be posted. The compact constructor throws {@link InvalidEntryException}
 * unless: key is 1..300 printable (journal keys carry a kind prefix such as "withdrawal:" on top of a 255-char client key) ASCII (0x21-0x7E), createdBy is non-blank, there are at least 2
 * postings, no amount is zero, account ids are distinct, all amounts share one currency, and the
 * postings sum to exactly 0 (overflow-safe via {@code Math.addExact}). Postings are defensively copied.
 */
public record NewEntry(long bankId, EntryKind kind, String idempotencyKey, String createdBy,
                       List<NewPosting> postings, Long simRunId, Long simTime) {

    /** Matches the journal_entry.idempotency_key CHECK (1..300); client keys are capped at 255 by callers. */
    public static final int MAX_KEY_LENGTH = 300;

    public NewEntry {
        if (kind == null) {
            throw new InvalidEntryException("kind is required");
        }
        if (idempotencyKey == null || idempotencyKey.isEmpty() || idempotencyKey.length() > MAX_KEY_LENGTH) {
            throw new InvalidEntryException("idempotencyKey must be 1..300 characters");
        }
        for (int i = 0; i < idempotencyKey.length(); i++) {
            char c = idempotencyKey.charAt(i);
            if (c < 0x21 || c > 0x7E) {
                throw new InvalidEntryException("idempotencyKey must be printable ASCII (0x21-0x7E)");
            }
        }
        if (createdBy == null || createdBy.isBlank()) {
            throw new InvalidEntryException("createdBy must not be blank");
        }
        if (postings == null) {
            throw new InvalidEntryException("postings are required");
        }
        for (NewPosting p : postings) {
            if (p == null) {
                throw new InvalidEntryException("postings must not contain null");
            }
        }
        postings = List.copyOf(postings);
        if (postings.size() < 2) {
            throw new InvalidEntryException("an entry needs at least 2 postings");
        }
        Currency currency = postings.get(0).amount().currency();
        Set<Long> ids = new HashSet<>();
        long sum = 0L;
        for (NewPosting p : postings) {
            Money amount = p.amount();
            if (amount.isZero()) {
                throw new InvalidEntryException("posting amount must not be zero");
            }
            if (!ids.add(p.accountId())) {
                throw new InvalidEntryException("duplicate accountId " + p.accountId());
            }
            if (!currency.equals(amount.currency())) {
                throw new InvalidEntryException("all postings must use one currency");
            }
            try {
                sum = Math.addExact(sum, amount.amountMinor());
            } catch (ArithmeticException e) {
                throw new InvalidEntryException("posting sum overflows");
            }
        }
        if (sum != 0L) {
            throw new InvalidEntryException("postings must sum to 0 but sum to " + sum);
        }
    }

    public static NewEntry of(long bankId, EntryKind kind, String key, String createdBy, NewPosting... postings) {
        Objects.requireNonNull(postings, "postings");
        return new NewEntry(bankId, kind, key, createdBy, List.of(postings), null, null);
    }
}
