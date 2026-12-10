package com.bankrun.treasury.web;

import com.bankrun.treasury.BankAccountIds;
import com.bankrun.treasury.CreatedBank;
import java.util.List;

/**
 * Success body of {@code POST /api/banks}. Built only from the persisted result, so the 201 and a 200 replay
 * serialize to identical bytes.
 */
public record CreatedBankResponseBody(
        long bankId,
        String name,
        String currency,
        long initialEquityMinor,
        Accounts accounts,
        List<Long> depositAccountIds) {

    /** Ids of the bank's singleton ledger accounts. */
    public record Accounts(
            long cashReserve,
            long equity,
            long hqlaL1,
            long hqlaL2a,
            long loans,
            long cbBorrowing,
            long fireSaleLoss,
            long cbPenaltyExpense) {

        static Accounts from(BankAccountIds ids) {
            return new Accounts(ids.cashReserve(), ids.equity(), ids.hqlaL1(), ids.hqlaL2a(), ids.loans(),
                    ids.cbBorrowing(), ids.fireSaleLoss(), ids.cbPenaltyExpense());
        }
    }

    public static CreatedBankResponseBody from(CreatedBank bank) {
        return new CreatedBankResponseBody(
                bank.bankId(),
                bank.name(),
                bank.currency(),
                bank.initialEquityMinor(),
                Accounts.from(bank.accounts()),
                bank.depositAccountIds());
    }
}
