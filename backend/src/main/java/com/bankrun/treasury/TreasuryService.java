package com.bankrun.treasury;

/** Public API of the treasury module. */
public interface TreasuryService {

    /**
     * Creates a bank with its initial balance sheet through ledger entries only (CAPITAL, DEPOSIT x n,
     * ASSET_PURCHASE). Idempotent on {@code idempotencyKey}: same key and payload replays the first result
     * ({@code replayed=true}); same key with a different payload throws the ledger's IdempotencyKeyReusedException.
     *
     * @throws InvalidBalanceSheetException equity not positive or amounts overflow
     * @throws IllegalArgumentException     malformed input (negative amounts, bad deposits or rate)
     */
    CreatedBank createBank(CreateBankCommand command);

    /** REPEATABLE_READ readOnly snapshot. @throws BankNotFoundException unknown or unmanaged bank */
    LiquidityReport liquidity(long bankId);

    /** Switches the central-bank facility lever. @throws BankNotFoundException unknown or unmanaged bank */
    void setCentralBankFacility(long bankId, boolean enabled);

    /** @throws BankNotFoundException unknown or unmanaged bank */
    BankStatus status(long bankId);

    /**
     * REQUIRED tx (joins the caller's). Internal only, no HTTP. Like {@link #createBank} with 1..1_000_000 deposits
     * posted in one batch; the stored seed deposit ids are left empty. There is no replay: an already used key throws
     * the ledger's DuplicateIdempotencyKeyException and the transaction rolls back.
     *
     * @throws InvalidBalanceSheetException equity not positive or amounts overflow
     * @throws IllegalArgumentException     malformed input (negative amounts, bad deposits or rate)
     * @throws com.bankrun.ledger.InvalidIdempotencyKeyException key or deposit key prefix outside {@code sim:}
     */
    CreatedBulkBank createBulkBank(BulkBankCommand command);

    /**
     * Closes or opens the withdrawal gate lever. Locks only the treasury profile, so it applies to withdrawals that
     * check the gate after it commits.
     *
     * @throws BankNotFoundException unknown or unmanaged bank
     */
    void setWithdrawalGate(long bankId, boolean closed);
}
