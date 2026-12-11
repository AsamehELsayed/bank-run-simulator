package com.bankrun.ledger;

import java.util.Arrays;
import java.util.Currency;

/**
 * Input of {@link BatchLedgerService#settleWithdrawals}. The compact constructor throws
 * {@link InvalidEntryException} unless: both arrays have the same length 1..1_000_000, amounts are positive, account
 * ids are distinct, the prefix is 1..280 printable ASCII characters and createdBy is non-blank. Arrays are copied.
 */
public record WithdrawalBatch(long bankId, Currency currency, long[] accountIds, long[] amountsMinor,
                              String journalKeyPrefix, String createdBy, long simRunId, long simTime) {

    static final int MAX_SIZE = 1_000_000;
    /** Leaves room under the 300-char journal key limit for "w" + account id or "wf" + iteration + step suffix. */
    private static final int MAX_PREFIX_LENGTH = 280;

    public WithdrawalBatch {
        if (currency == null) {
            throw new InvalidEntryException("currency is required");
        }
        if (accountIds == null || amountsMinor == null || accountIds.length != amountsMinor.length
                || accountIds.length < 1 || accountIds.length > MAX_SIZE) {
            throw new InvalidEntryException("accountIds and amountsMinor must have the same length 1.." + MAX_SIZE);
        }
        accountIds = accountIds.clone();
        amountsMinor = amountsMinor.clone();
        for (long amount : amountsMinor) {
            if (amount <= 0) {
                throw new InvalidEntryException("withdrawal amounts must be positive");
            }
        }
        long[] sorted = accountIds.clone();
        Arrays.sort(sorted);
        for (int i = 1; i < sorted.length; i++) {
            if (sorted[i] == sorted[i - 1]) {
                throw new InvalidEntryException("duplicate accountId " + sorted[i]);
            }
        }
        validateKeyAndActor(journalKeyPrefix, createdBy);
    }

    static void validateKeyAndActor(String journalKeyPrefix, String createdBy) {
        if (journalKeyPrefix == null || journalKeyPrefix.isEmpty() || journalKeyPrefix.length() > MAX_PREFIX_LENGTH) {
            throw new InvalidEntryException("journalKeyPrefix must be 1.." + MAX_PREFIX_LENGTH + " characters");
        }
        for (int i = 0; i < journalKeyPrefix.length(); i++) {
            char c = journalKeyPrefix.charAt(i);
            if (c < 0x21 || c > 0x7E) {
                throw new InvalidEntryException("journalKeyPrefix must be printable ASCII (0x21-0x7E)");
            }
        }
        if (createdBy == null || createdBy.isBlank()) {
            throw new InvalidEntryException("createdBy must not be blank");
        }
    }
}
