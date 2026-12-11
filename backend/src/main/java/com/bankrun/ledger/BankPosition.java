package com.bankrun.ledger;

/** The balance sheet and the deposit exposure of one bank, read from the same rows in one statement. */
public record BankPosition(BalanceSheet sheet, DepositExposure exposure) {}
