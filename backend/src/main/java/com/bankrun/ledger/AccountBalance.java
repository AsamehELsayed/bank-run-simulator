package com.bankrun.ledger;

import com.bankrun.common.Money;
import java.util.Objects;

/** Account balance in natural sign ({@code normalSign * SUM(postings)}). */
public record AccountBalance(long accountId, Money balance, boolean allowNegative) {

    public AccountBalance {
        Objects.requireNonNull(balance, "balance");
    }
}
