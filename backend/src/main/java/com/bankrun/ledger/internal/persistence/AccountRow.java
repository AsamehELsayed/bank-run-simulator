package com.bankrun.ledger.internal.persistence;

import com.bankrun.ledger.AccountType;

/** A row of {@code account}. {@code customerId} is null for non-customer accounts. */
public record AccountRow(long id, long bankId, AccountType type, String currency, Long customerId) {}
