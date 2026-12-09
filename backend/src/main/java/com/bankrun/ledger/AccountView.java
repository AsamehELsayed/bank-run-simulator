package com.bankrun.ledger;

import java.util.Currency;

/** Read-only description of a ledger account. {@code customerId} is null for non-customer accounts. */
public record AccountView(long id, long bankId, AccountType type, Currency currency, Long customerId) {}
