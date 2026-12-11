-- M5: optional sharded cash reserve. Shard 0 is the primary reserve; shards 1..n-1 spread the hot row.
ALTER TABLE account
    ADD COLUMN shard_no SMALLINT NOT NULL DEFAULT 0,
    ADD CONSTRAINT ck_account_shard CHECK (shard_no >= 0 AND (shard_no = 0 OR type = 'CASH_RESERVE'));

DROP INDEX ux_account_bank_singleton;
CREATE UNIQUE INDEX ux_account_bank_singleton ON account (bank_id, type, shard_no)
    WHERE type IN ('CASH_RESERVE', 'EQUITY');

ALTER TABLE journal_entry
    DROP CONSTRAINT ck_journal_entry_kind,
    ADD CONSTRAINT ck_journal_entry_kind CHECK (kind IN ('CAPITAL', 'DEPOSIT', 'WITHDRAWAL', 'ASSET_PURCHASE',
                                                         'ASSET_SALE', 'CB_LOAN', 'FIRE_SALE', 'RESERVE_TRANSFER'));
