-- TRUNCATE bypasses the row-level append-only triggers of V3; forbid it at statement level.
CREATE FUNCTION ledger_forbid_truncate() RETURNS trigger AS
$$
BEGIN
    RAISE EXCEPTION 'ledger is append-only: TRUNCATE on % is forbidden', TG_TABLE_NAME
        USING ERRCODE = '55000';
END;
$$ LANGUAGE plpgsql;

CREATE TRIGGER trg_posting_no_truncate
    BEFORE TRUNCATE ON posting
    FOR EACH STATEMENT EXECUTE FUNCTION ledger_forbid_truncate();

CREATE TRIGGER trg_journal_entry_no_truncate
    BEFORE TRUNCATE ON journal_entry
    FOR EACH STATEMENT EXECUTE FUNCTION ledger_forbid_truncate();
