package com.bankrun.treasury;

/** Ids of the singleton ledger accounts of a treasury-managed bank. */
public record BankAccountIds(long cashReserve, long equity, long hqlaL1, long hqlaL2a, long loans,
                             long cbBorrowing, long fireSaleLoss, long cbPenaltyExpense) {}
