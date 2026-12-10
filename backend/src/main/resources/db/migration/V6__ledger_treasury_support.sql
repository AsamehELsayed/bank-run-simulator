-- M2.1: ledger support for treasury. New account type, new entry kinds, treasury singleton accounts,
-- BANK_FAILED reject reason. Constraint names verified against pg_constraint after V1..V5.

ALTER TABLE account
    DROP CONSTRAINT account_type_check,
    ADD CONSTRAINT ck_account_type CHECK (type IN ('CUSTOMER_DEPOSIT', 'CASH_RESERVE', 'HQLA_L1', 'HQLA_L2A',
                                                   'LOANS', 'CB_BORROWING', 'EQUITY', 'FIRE_SALE_LOSS',
                                                   'CB_PENALTY_EXPENSE'));

ALTER TABLE journal_entry
    DROP CONSTRAINT journal_entry_kind_check,
    ADD CONSTRAINT ck_journal_entry_kind CHECK (kind IN ('CAPITAL', 'DEPOSIT', 'WITHDRAWAL', 'ASSET_PURCHASE',
                                                         'ASSET_SALE', 'CB_LOAN', 'FIRE_SALE'));

-- One of each treasury account per bank.
CREATE UNIQUE INDEX ux_account_bank_singleton_treasury ON account (bank_id, type)
    WHERE type IN ('HQLA_L1', 'HQLA_L2A', 'LOANS', 'CB_BORROWING', 'FIRE_SALE_LOSS', 'CB_PENALTY_EXPENSE');

ALTER TABLE withdrawal_request
    ADD CONSTRAINT ck_withdrawal_request_reject_reason
        CHECK (reject_reason IS NULL OR reject_reason IN ('INSUFFICIENT_FUNDS', 'BANK_FAILED'));
