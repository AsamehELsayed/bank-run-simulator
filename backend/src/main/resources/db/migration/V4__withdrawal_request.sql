-- M1.3: withdrawal requests (idempotent through a unique key). No mutation trigger:
-- later milestones move QUEUED -> SETTLED.

CREATE TABLE withdrawal_request (
    id                  BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    account_id          BIGINT      NOT NULL,
    amount_minor        BIGINT      NOT NULL CHECK (amount_minor > 0),
    currency            CHAR(3)     NOT NULL,
    status              TEXT        NOT NULL CHECK (status IN ('PENDING', 'SETTLED', 'REJECTED', 'QUEUED')),
    reject_reason       TEXT        NULL,
    idempotency_key     TEXT        NOT NULL CHECK (char_length(idempotency_key) BETWEEN 1 AND 255),
    journal_entry_id    BIGINT      NULL REFERENCES journal_entry (id),
    balance_after_minor BIGINT      NULL,
    requested_at        TIMESTAMPTZ NOT NULL DEFAULT now(),
    settled_at          TIMESTAMPTZ NULL,
    FOREIGN KEY (account_id, currency) REFERENCES account (id, currency),
    CONSTRAINT ux_withdrawal_request_idempotency_key UNIQUE (idempotency_key),
    CONSTRAINT ux_withdrawal_request_entry UNIQUE (journal_entry_id),
    CHECK (status <> 'SETTLED' OR (journal_entry_id IS NOT NULL AND settled_at IS NOT NULL
                                   AND balance_after_minor IS NOT NULL)),
    CHECK (status <> 'REJECTED' OR (reject_reason IS NOT NULL AND journal_entry_id IS NULL))
);

CREATE INDEX ix_withdrawal_request_account ON withdrawal_request (account_id);
