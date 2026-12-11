package com.bankrun.ledger;

/**
 * Input of {@link BatchLedgerService#openFundedDepositAccounts}. The compact constructor throws
 * {@link InvalidEntryException} unless: 1..1_000_000 opening balances, each positive and with a total that fits a
 * long, a prefix of 1..280 printable ASCII characters and a non-blank createdBy. The array is copied.
 */
public record OpenDepositAccountsCommand(long bankId, long[] openingMinor, String journalKeyPrefix, String createdBy,
                                         Long simRunId, Long simTime) {

    public OpenDepositAccountsCommand {
        if (openingMinor == null || openingMinor.length < 1 || openingMinor.length > WithdrawalBatch.MAX_SIZE) {
            throw new InvalidEntryException("openingMinor must hold 1.." + WithdrawalBatch.MAX_SIZE + " balances");
        }
        openingMinor = openingMinor.clone();
        long total = 0L;
        for (long opening : openingMinor) {
            if (opening <= 0) {
                throw new InvalidEntryException("opening balances must be positive");
            }
            try {
                total = Math.addExact(total, opening);
            } catch (ArithmeticException e) {
                throw new InvalidEntryException("opening balances overflow");
            }
        }
        WithdrawalBatch.validateKeyAndActor(journalKeyPrefix, createdBy);
    }
}
