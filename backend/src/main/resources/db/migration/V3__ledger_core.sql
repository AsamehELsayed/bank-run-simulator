-- M1.3: double-entry ledger core with database-level backstops.
-- Sign convention: posting.amount_minor is signed, debit > 0, credit < 0; SUM per entry = 0.
-- account_balance.balance_minor is in the natural sign: normal_sign * SUM(postings).

CREATE TABLE bank (
    id         BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    name       TEXT        NOT NULL CHECK (char_length(name) BETWEEN 1 AND 200),
    currency   CHAR(3)     NOT NULL CHECK (currency ~ '^[A-Z]{3}$'),
    created_at TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE TABLE account (
    id          BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    bank_id     BIGINT      NOT NULL REFERENCES bank (id),
    type        TEXT        NOT NULL CHECK (type IN ('CUSTOMER_DEPOSIT', 'CASH_RESERVE', 'HQLA_L1', 'HQLA_L2A',
                                                     'LOANS', 'CB_BORROWING', 'EQUITY', 'FIRE_SALE_LOSS')),
    customer_id BIGINT      NULL,
    currency    CHAR(3)     NOT NULL CHECK (currency ~ '^[A-Z]{3}$'),
    created_at  TIMESTAMPTZ NOT NULL DEFAULT now(),
    CONSTRAINT ux_account_id_currency UNIQUE (id, currency),
    CHECK (type = 'CUSTOMER_DEPOSIT' OR customer_id IS NULL)
);

CREATE INDEX ix_account_bank ON account (bank_id);

-- One cash reserve and one equity account per bank (M5 sharded reserves replace this).
CREATE UNIQUE INDEX ux_account_bank_singleton ON account (bank_id, type)
    WHERE type IN ('CASH_RESERVE', 'EQUITY');

CREATE TABLE account_balance (
    account_id     BIGINT      PRIMARY KEY,
    currency       CHAR(3)     NOT NULL,
    normal_sign    SMALLINT    NOT NULL CHECK (normal_sign IN (-1, 1)),
    allow_negative BOOLEAN     NOT NULL DEFAULT false,
    balance_minor  BIGINT      NOT NULL DEFAULT 0,
    version        BIGINT      NOT NULL DEFAULT 0,
    updated_at     TIMESTAMPTZ NOT NULL DEFAULT now(),
    FOREIGN KEY (account_id, currency) REFERENCES account (id, currency),
    CONSTRAINT ck_account_balance_non_negative CHECK (allow_negative OR balance_minor >= 0)
);

CREATE TABLE journal_entry (
    id              BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    bank_id         BIGINT      NOT NULL REFERENCES bank (id),
    sim_run_id      BIGINT      NULL,
    kind            TEXT        NOT NULL CHECK (kind IN ('CAPITAL', 'DEPOSIT', 'WITHDRAWAL')),
    idempotency_key TEXT        NOT NULL CHECK (char_length(idempotency_key) BETWEEN 1 AND 300),
    occurred_at     TIMESTAMPTZ NOT NULL DEFAULT now(),
    sim_time        BIGINT      NULL,
    created_by      TEXT        NOT NULL,
    CONSTRAINT ux_journal_entry_idempotency_key UNIQUE (idempotency_key)
);

CREATE INDEX ix_journal_entry_bank ON journal_entry (bank_id);

CREATE TABLE posting (
    id           BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    entry_id     BIGINT  NOT NULL REFERENCES journal_entry (id),
    account_id   BIGINT  NOT NULL,
    amount_minor BIGINT  NOT NULL CHECK (amount_minor <> 0),
    currency     CHAR(3) NOT NULL,
    FOREIGN KEY (account_id, currency) REFERENCES account (id, currency)
);

CREATE INDEX ix_posting_entry ON posting (entry_id);
CREATE INDEX ix_posting_account ON posting (account_id);

-- Append-only: postings and journal entries can never be updated or deleted.
CREATE FUNCTION ledger_forbid_mutation() RETURNS trigger AS
$$
BEGIN
    RAISE EXCEPTION 'ledger is append-only: % on % is forbidden', TG_OP, TG_TABLE_NAME
        USING ERRCODE = '55000';
END;
$$ LANGUAGE plpgsql;

CREATE TRIGGER trg_posting_append_only
    BEFORE UPDATE OR DELETE ON posting
    FOR EACH ROW EXECUTE FUNCTION ledger_forbid_mutation();

CREATE TRIGGER trg_journal_entry_append_only
    BEFORE UPDATE OR DELETE ON journal_entry
    FOR EACH ROW EXECUTE FUNCTION ledger_forbid_mutation();

-- Deferred check at commit: every entry has >= 2 postings, SUM = 0 and a single currency.
CREATE FUNCTION ledger_check_entry_balanced() RETURNS trigger AS
$$
DECLARE
    v_entry_id BIGINT;
    v_count    BIGINT;
    v_sum      NUMERIC;
    v_ccy      BIGINT;
BEGIN
    IF TG_TABLE_NAME = 'posting' THEN
        v_entry_id := NEW.entry_id;
    ELSE
        v_entry_id := NEW.id;
    END IF;

    SELECT COUNT(*), COALESCE(SUM(amount_minor)::NUMERIC, 0), COUNT(DISTINCT currency)
      INTO v_count, v_sum, v_ccy
      FROM posting
     WHERE entry_id = v_entry_id;

    IF v_count < 2 OR v_sum <> 0 OR v_ccy <> 1 THEN
        RAISE EXCEPTION 'journal entry % is invalid: postings=%, sum=%, currencies=%',
            v_entry_id, v_count, v_sum, v_ccy
            USING ERRCODE = '23514';
    END IF;
    RETURN NULL;
END;
$$ LANGUAGE plpgsql;

CREATE CONSTRAINT TRIGGER trg_posting_entry_balanced
    AFTER INSERT ON posting
    DEFERRABLE INITIALLY DEFERRED
    FOR EACH ROW EXECUTE FUNCTION ledger_check_entry_balanced();

CREATE CONSTRAINT TRIGGER trg_journal_entry_balanced
    AFTER INSERT ON journal_entry
    DEFERRABLE INITIALLY DEFERRED
    FOR EACH ROW EXECUTE FUNCTION ledger_check_entry_balanced();
