package com.bankrun.ledger;

import java.util.Currency;

/** Ids of the singleton accounts created when a bank is opened. */
public record BankAccounts(long bankId, Currency currency, long cashReserveAccountId, long equityAccountId) {}
