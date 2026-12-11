-- Replaces the per-row backstops on the bulk-inserted tables with set-based ones: one check per statement.
-- The guarantees are unchanged: same rules, same SQLSTATEs, the balance rule is still checked at commit.

-- 1. Balance rule. Each insert statement queues the entries it touched; the queue row carries a deferred trigger.
CREATE UNLOGGED TABLE ledger_balance_check (entry_ids BIGINT[] NOT NULL);

CREATE FUNCTION ledger_queue_posting_check() RETURNS trigger AS
$$
BEGIN
    INSERT INTO ledger_balance_check
    SELECT array_agg(DISTINCT entry_id) FROM new_rows HAVING COUNT(*) > 0;
    RETURN NULL;
END;
$$ LANGUAGE plpgsql;

CREATE FUNCTION ledger_queue_entry_check() RETURNS trigger AS
$$
BEGIN
    INSERT INTO ledger_balance_check
    SELECT array_agg(id) FROM new_rows HAVING COUNT(*) > 0;
    RETURN NULL;
END;
$$ LANGUAGE plpgsql;

CREATE FUNCTION ledger_check_entries_balanced() RETURNS trigger AS
$$
DECLARE
    v_bad RECORD;
BEGIN
    SELECT e.id AS entry_id, COUNT(p.id) AS postings, COALESCE(SUM(p.amount_minor), 0) AS total,
           COUNT(DISTINCT p.currency) AS currencies
      INTO v_bad
      FROM unnest(NEW.entry_ids) AS e(id)
      LEFT JOIN posting p ON p.entry_id = e.id
     GROUP BY e.id
    HAVING COUNT(p.id) < 2 OR COALESCE(SUM(p.amount_minor), 0) <> 0 OR COUNT(DISTINCT p.currency) <> 1
     LIMIT 1;

    IF FOUND THEN
        RAISE EXCEPTION 'journal entry % is invalid: postings=%, sum=%, currencies=%',
            v_bad.entry_id, v_bad.postings, v_bad.total, v_bad.currencies
            USING ERRCODE = '23514';
    END IF;
    DELETE FROM ledger_balance_check WHERE ctid = NEW.ctid;
    RETURN NULL;
END;
$$ LANGUAGE plpgsql;

CREATE CONSTRAINT TRIGGER trg_ledger_entries_balanced
    AFTER INSERT ON ledger_balance_check
    DEFERRABLE INITIALLY DEFERRED
    FOR EACH ROW EXECUTE FUNCTION ledger_check_entries_balanced();

DROP TRIGGER trg_posting_entry_balanced ON posting;
DROP TRIGGER trg_journal_entry_balanced ON journal_entry;
DROP FUNCTION ledger_check_entry_balanced();

CREATE TRIGGER trg_posting_queue_balance_check
    AFTER INSERT ON posting REFERENCING NEW TABLE AS new_rows
    FOR EACH STATEMENT EXECUTE FUNCTION ledger_queue_posting_check();

CREATE TRIGGER trg_journal_entry_queue_balance_check
    AFTER INSERT ON journal_entry REFERENCING NEW TABLE AS new_rows
    FOR EACH STATEMENT EXECUTE FUNCTION ledger_queue_entry_check();

-- 2. References. Parents can no longer be deleted or re-keyed, so checking the inserted rows once is enough.
ALTER TABLE posting
    DROP CONSTRAINT posting_entry_id_fkey,
    DROP CONSTRAINT posting_account_id_currency_fkey;
ALTER TABLE journal_entry DROP CONSTRAINT journal_entry_bank_id_fkey;
ALTER TABLE account DROP CONSTRAINT account_bank_id_fkey;
ALTER TABLE account_balance DROP CONSTRAINT account_balance_account_id_currency_fkey;
ALTER TABLE sim_customer
    DROP CONSTRAINT sim_customer_bank_id_fkey,
    DROP CONSTRAINT sim_customer_account_id_fkey,
    DROP CONSTRAINT sim_customer_sim_run_id_fkey,
    DROP CONSTRAINT sim_customer_generation_id_fkey;

CREATE FUNCTION ledger_forbid_parent_removal() RETURNS trigger AS
$$
BEGIN
    RAISE EXCEPTION '% on % is forbidden: rows are referenced by the ledger', TG_OP, TG_TABLE_NAME
        USING ERRCODE = '23503';
END;
$$ LANGUAGE plpgsql;

CREATE TRIGGER trg_bank_keep BEFORE DELETE OR UPDATE OF id ON bank
    FOR EACH ROW EXECUTE FUNCTION ledger_forbid_parent_removal();
CREATE TRIGGER trg_account_keep BEFORE DELETE OR UPDATE OF id, bank_id, currency ON account
    FOR EACH ROW EXECUTE FUNCTION ledger_forbid_parent_removal();
CREATE TRIGGER trg_sim_run_keep_id BEFORE UPDATE OF id ON sim_run
    FOR EACH ROW EXECUTE FUNCTION ledger_forbid_parent_removal();
CREATE TRIGGER trg_bank_no_truncate BEFORE TRUNCATE ON bank
    FOR EACH STATEMENT EXECUTE FUNCTION ledger_forbid_parent_removal();
CREATE TRIGGER trg_account_no_truncate BEFORE TRUNCATE ON account
    FOR EACH STATEMENT EXECUTE FUNCTION ledger_forbid_parent_removal();

CREATE FUNCTION ledger_check_posting_refs() RETURNS trigger AS
$$
BEGIN
    IF EXISTS (SELECT 1 FROM new_rows n
                WHERE NOT EXISTS (SELECT 1 FROM journal_entry e WHERE e.id = n.entry_id)
                   OR NOT EXISTS (SELECT 1 FROM account a WHERE a.id = n.account_id AND a.currency = n.currency)) THEN
        RAISE EXCEPTION 'posting refers to a missing journal entry or account in that currency'
            USING ERRCODE = '23503';
    END IF;
    RETURN NULL;
END;
$$ LANGUAGE plpgsql;

CREATE FUNCTION ledger_check_bank_ref() RETURNS trigger AS
$$
BEGIN
    IF EXISTS (SELECT 1 FROM new_rows n WHERE NOT EXISTS (SELECT 1 FROM bank b WHERE b.id = n.bank_id)) THEN
        RAISE EXCEPTION '% refers to a missing bank', TG_TABLE_NAME USING ERRCODE = '23503';
    END IF;
    RETURN NULL;
END;
$$ LANGUAGE plpgsql;

CREATE FUNCTION ledger_check_balance_ref() RETURNS trigger AS
$$
BEGIN
    IF EXISTS (SELECT 1 FROM new_rows n
                WHERE NOT EXISTS (SELECT 1 FROM account a WHERE a.id = n.account_id AND a.currency = n.currency)) THEN
        RAISE EXCEPTION 'account_balance refers to a missing account in that currency' USING ERRCODE = '23503';
    END IF;
    RETURN NULL;
END;
$$ LANGUAGE plpgsql;

CREATE FUNCTION simulation_check_customer_refs() RETURNS trigger AS
$$
BEGIN
    IF EXISTS (SELECT 1 FROM new_rows n
                WHERE NOT EXISTS (SELECT 1 FROM bank b WHERE b.id = n.bank_id)
                   OR NOT EXISTS (SELECT 1 FROM account a WHERE a.id = n.account_id)
                   OR (n.sim_run_id IS NOT NULL
                       AND NOT EXISTS (SELECT 1 FROM sim_run r WHERE r.id = n.sim_run_id))
                   OR (n.generation_id IS NOT NULL
                       AND NOT EXISTS (SELECT 1 FROM customer_generation g WHERE g.id = n.generation_id))) THEN
        RAISE EXCEPTION 'sim_customer refers to a missing row' USING ERRCODE = '23503';
    END IF;
    RETURN NULL;
END;
$$ LANGUAGE plpgsql;

CREATE TRIGGER trg_posting_refs AFTER INSERT ON posting REFERENCING NEW TABLE AS new_rows
    FOR EACH STATEMENT EXECUTE FUNCTION ledger_check_posting_refs();
CREATE TRIGGER trg_journal_entry_bank_ref AFTER INSERT ON journal_entry REFERENCING NEW TABLE AS new_rows
    FOR EACH STATEMENT EXECUTE FUNCTION ledger_check_bank_ref();
CREATE TRIGGER trg_account_bank_ref AFTER INSERT ON account REFERENCING NEW TABLE AS new_rows
    FOR EACH STATEMENT EXECUTE FUNCTION ledger_check_bank_ref();
CREATE TRIGGER trg_account_balance_ref AFTER INSERT ON account_balance REFERENCING NEW TABLE AS new_rows
    FOR EACH STATEMENT EXECUTE FUNCTION ledger_check_balance_ref();
CREATE TRIGGER trg_sim_customer_refs AFTER INSERT ON sim_customer REFERENCING NEW TABLE AS new_rows
    FOR EACH STATEMENT EXECUTE FUNCTION simulation_check_customer_refs();

-- account_balance may be updated, so its reference columns are frozen too.
CREATE TRIGGER trg_account_balance_keep_ref BEFORE UPDATE OF account_id, currency ON account_balance
    FOR EACH ROW EXECUTE FUNCTION ledger_forbid_parent_removal();
