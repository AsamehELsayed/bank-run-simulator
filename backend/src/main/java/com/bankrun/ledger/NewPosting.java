package com.bankrun.ledger;

import com.bankrun.common.Money;
import java.util.Objects;

/** One signed leg of a journal entry: debit is positive, credit is negative, never zero. */
public record NewPosting(long accountId, Money amount) {

    public NewPosting {
        Objects.requireNonNull(amount, "amount");
    }
}
