-- Treasury: asset-class reference data and per-bank treasury profile (owned by the treasury module).

CREATE TABLE asset_class (
    code               TEXT         PRIMARY KEY CHECK (code IN ('CASH', 'HQLA_L1', 'HQLA_L2A', 'LOANS')),
    account_type       TEXT         NOT NULL UNIQUE,
    haircut            NUMERIC(9,6) NOT NULL CHECK (haircut BETWEEN 0 AND 1),
    fire_sale_discount NUMERIC(9,6) NOT NULL CHECK (fire_sale_discount >= 0 AND fire_sale_discount < 1),
    cb_haircut         NUMERIC(9,6) NULL CHECK (cb_haircut IS NULL OR (cb_haircut >= 0 AND cb_haircut < 1)),
    liquidation_hours  INT          NOT NULL CHECK (liquidation_hours >= 0),
    waterfall_rank     SMALLINT     NOT NULL UNIQUE
);

INSERT INTO asset_class (code, account_type, haircut, fire_sale_discount, cb_haircut, liquidation_hours, waterfall_rank)
VALUES ('CASH',     'CASH_RESERVE', '0.000000', '0.000000', NULL,       0,  1),
       ('HQLA_L1',  'HQLA_L1',      '0.000000', '0.000000', NULL,       2,  2),
       ('HQLA_L2A', 'HQLA_L2A',     '0.150000', '0.050000', NULL,       24, 3),
       ('LOANS',    'LOANS',        '1.000000', '0.300000', '0.250000', 72, 5);

CREATE TABLE bank_treasury (
    bank_id                     BIGINT       PRIMARY KEY REFERENCES bank (id),
    currency                    CHAR(3)      NOT NULL,
    idempotency_key             TEXT         NOT NULL CHECK (char_length(idempotency_key) BETWEEN 1 AND 255),
    request_sha256              CHAR(64)     NOT NULL,
    status                      TEXT         NOT NULL DEFAULT 'OPERATING' CHECK (status IN ('OPERATING', 'FAILED')),
    failure_reason              TEXT         NULL CHECK (failure_reason IN ('ILLIQUID', 'INSOLVENT')),
    failed_at                   TIMESTAMPTZ  NULL,
    failed_by_key               TEXT         NULL,
    cb_facility_enabled         BOOLEAN      NOT NULL,
    cb_penalty_rate             NUMERIC(9,6) NOT NULL CHECK (cb_penalty_rate >= 0 AND cb_penalty_rate < 1),
    deposit_insurance_cap_minor BIGINT       NOT NULL CHECK (deposit_insurance_cap_minor >= 0),
    initial_equity_minor        BIGINT       NOT NULL CHECK (initial_equity_minor > 0),
    cash_account_id             BIGINT       NOT NULL REFERENCES account (id),
    equity_account_id           BIGINT       NOT NULL REFERENCES account (id),
    hqla_l1_account_id          BIGINT       NOT NULL REFERENCES account (id),
    hqla_l2a_account_id         BIGINT       NOT NULL REFERENCES account (id),
    loans_account_id            BIGINT       NOT NULL REFERENCES account (id),
    cb_borrowing_account_id     BIGINT       NOT NULL REFERENCES account (id),
    fire_sale_loss_account_id   BIGINT       NOT NULL REFERENCES account (id),
    cb_penalty_account_id       BIGINT       NOT NULL REFERENCES account (id),
    seed_deposit_account_ids    BIGINT[]     NOT NULL,
    created_at                  TIMESTAMPTZ  NOT NULL DEFAULT now(),
    CONSTRAINT ux_bank_treasury_idempotency_key UNIQUE (idempotency_key),
    CONSTRAINT ck_bank_treasury_status CHECK (
        (status = 'OPERATING' AND failure_reason IS NULL AND failed_at IS NULL)
        OR (status = 'FAILED' AND failure_reason IS NOT NULL AND failed_at IS NOT NULL))
);

-- FAILED is terminal; the bank's identity and account wiring never change; rows are never deleted.
CREATE FUNCTION bank_treasury_guard() RETURNS trigger AS
$$
BEGIN
    IF TG_OP = 'DELETE' THEN
        RAISE EXCEPTION 'bank_treasury rows cannot be deleted' USING ERRCODE = '55000';
    END IF;
    IF OLD.status = 'FAILED'
       AND (NEW.status IS DISTINCT FROM OLD.status
            OR NEW.failure_reason IS DISTINCT FROM OLD.failure_reason
            OR NEW.failed_at IS DISTINCT FROM OLD.failed_at
            OR NEW.failed_by_key IS DISTINCT FROM OLD.failed_by_key) THEN
        RAISE EXCEPTION 'bank % is FAILED: failure state is terminal', OLD.bank_id USING ERRCODE = '55000';
    END IF;
    IF NEW.idempotency_key IS DISTINCT FROM OLD.idempotency_key
       OR NEW.request_sha256 IS DISTINCT FROM OLD.request_sha256
       OR NEW.cash_account_id IS DISTINCT FROM OLD.cash_account_id
       OR NEW.equity_account_id IS DISTINCT FROM OLD.equity_account_id
       OR NEW.hqla_l1_account_id IS DISTINCT FROM OLD.hqla_l1_account_id
       OR NEW.hqla_l2a_account_id IS DISTINCT FROM OLD.hqla_l2a_account_id
       OR NEW.loans_account_id IS DISTINCT FROM OLD.loans_account_id
       OR NEW.cb_borrowing_account_id IS DISTINCT FROM OLD.cb_borrowing_account_id
       OR NEW.fire_sale_loss_account_id IS DISTINCT FROM OLD.fire_sale_loss_account_id
       OR NEW.cb_penalty_account_id IS DISTINCT FROM OLD.cb_penalty_account_id
       OR NEW.seed_deposit_account_ids IS DISTINCT FROM OLD.seed_deposit_account_ids
       OR NEW.initial_equity_minor IS DISTINCT FROM OLD.initial_equity_minor THEN
        RAISE EXCEPTION 'bank_treasury immutable column changed for bank %', OLD.bank_id USING ERRCODE = '55000';
    END IF;
    RETURN NEW;
END;
$$ LANGUAGE plpgsql;

CREATE TRIGGER trg_bank_treasury_guard
    BEFORE UPDATE OR DELETE ON bank_treasury
    FOR EACH ROW EXECUTE FUNCTION bank_treasury_guard();
