package com.bankrun.ledger;

import com.bankrun.common.Money;
import java.util.Objects;

/**
 * Request to withdraw {@code amount} from a customer deposit account. {@code requestedBy} becomes the journal
 * entry's {@code created_by}. The idempotency key is validated by the service (not here) so that a bad key
 * surfaces as {@link InvalidIdempotencyKeyException}.
 *
 * @throws IllegalArgumentException if the amount is not positive
 */
public record WithdrawalCommand(long accountId, Money amount, String idempotencyKey, String requestedBy) {

    public WithdrawalCommand {
        Objects.requireNonNull(amount, "amount");
        Objects.requireNonNull(requestedBy, "requestedBy");
        if (!amount.isPositive()) {
            throw new IllegalArgumentException("withdrawal amount must be positive");
        }
        if (requestedBy.isBlank()) {
            throw new IllegalArgumentException("requestedBy must not be blank");
        }
    }
}
