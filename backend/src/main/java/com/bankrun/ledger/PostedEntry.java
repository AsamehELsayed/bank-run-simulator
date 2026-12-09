package com.bankrun.ledger;

import com.bankrun.common.Money;
import java.time.Instant;
import java.util.List;
import java.util.Map;

/** A journal entry as persisted, with the natural-sign balance of each touched account after posting. */
public record PostedEntry(long entryId, long bankId, EntryKind kind, String idempotencyKey,
                          Instant occurredAt, List<NewPosting> postings, Map<Long, Money> balancesAfter) {

    public PostedEntry {
        postings = List.copyOf(postings);
        balancesAfter = Map.copyOf(balancesAfter);
    }
}
