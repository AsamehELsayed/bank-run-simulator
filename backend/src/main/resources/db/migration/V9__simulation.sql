-- Simulation: scenarios, economic runs and synthetic customers (owned by the simulation module).

CREATE TABLE scenario (
  id BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
  code TEXT NULL CHECK (code ~ '^[A-Z][A-Z0-9_]{1,39}$'),
  name TEXT NOT NULL CHECK (char_length(name) BETWEEN 1 AND 200),
  description TEXT NULL CHECK (char_length(description) <= 2000),
  built_in BOOLEAN NOT NULL,
  params JSONB NOT NULL,
  params_sha256 CHAR(64) NOT NULL,
  created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
  CONSTRAINT ck_scenario_builtin_code CHECK (built_in = (code IS NOT NULL)),
  CONSTRAINT ux_scenario_code_sha UNIQUE (code, params_sha256));

CREATE TABLE sim_run (
  id BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
  scenario_id BIGINT NOT NULL REFERENCES scenario(id),
  idempotency_key TEXT NOT NULL CHECK (char_length(idempotency_key) BETWEEN 1 AND 255),
  request_sha256 CHAR(64) NOT NULL,
  seed BIGINT NOT NULL,
  customer_count INT NOT NULL CHECK (customer_count BETWEEN 1 AND 1000000),
  duration_sim_seconds BIGINT NOT NULL CHECK (duration_sim_seconds BETWEEN 3600 AND 604800),
  tick_sim_seconds INT NOT NULL CHECK (tick_sim_seconds IN (60, 300, 900)),
  params JSONB NOT NULL, params_sha256 CHAR(64) NOT NULL,
  status TEXT NOT NULL DEFAULT 'QUEUED' CHECK (status IN ('QUEUED','RUNNING','COMPLETED','ABORTED','ERROR')),
  bank_id BIGINT NULL REFERENCES bank(id),
  sim_time BIGINT NOT NULL DEFAULT 0 CHECK (sim_time >= 0),
  snapshot_count INT NOT NULL DEFAULT 0 CHECK (snapshot_count >= 0),
  outcome TEXT NULL CHECK (outcome IN ('SURVIVED','FAILED')),
  failure_reason TEXT NULL CHECK (failure_reason IN ('ILLIQUID','INSOLVENT')),
  failed_at_sim_time BIGINT NULL,
  result_sha256 CHAR(64) NULL,
  error_code TEXT NULL CHECK (error_code IN ('ENGINE_ERROR','RESTART')),
  created_at TIMESTAMPTZ NOT NULL DEFAULT now(), started_at TIMESTAMPTZ NULL, finished_at TIMESTAMPTZ NULL,
  CONSTRAINT ux_sim_run_idempotency_key UNIQUE (idempotency_key),
  CONSTRAINT ck_sim_run_completed CHECK (status <> 'COMPLETED' OR (outcome IS NOT NULL AND result_sha256 IS NOT NULL AND finished_at IS NOT NULL)),
  CONSTRAINT ck_sim_run_failed CHECK (outcome IS DISTINCT FROM 'FAILED' OR (failed_at_sim_time IS NOT NULL AND failure_reason IS NOT NULL)),
  CONSTRAINT ck_sim_run_not_failed CHECK (outcome IS NOT DISTINCT FROM 'FAILED' OR (failed_at_sim_time IS NULL AND failure_reason IS NULL)),
  CONSTRAINT ck_sim_run_terminal CHECK (status NOT IN ('ABORTED','ERROR') OR (finished_at IS NOT NULL AND error_code IS NOT NULL)));
CREATE INDEX ix_sim_run_pending ON sim_run (status) WHERE status IN ('QUEUED','RUNNING');

CREATE TABLE customer_generation (
  id BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
  bank_id BIGINT NOT NULL REFERENCES bank(id),
  idempotency_key TEXT NOT NULL CHECK (char_length(idempotency_key) BETWEEN 1 AND 255),
  request_sha256 CHAR(64) NOT NULL, seed BIGINT NOT NULL,
  customer_count INT NOT NULL CHECK (customer_count BETWEEN 1 AND 100000),
  total_deposits_minor BIGINT NOT NULL CHECK (total_deposits_minor > 0), currency CHAR(3) NOT NULL,
  retail_count INT NOT NULL, sme_count INT NOT NULL, corporate_count INT NOT NULL,
  created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
  CONSTRAINT ux_customer_generation_idempotency_key UNIQUE (idempotency_key),
  CHECK (retail_count + sme_count + corporate_count = customer_count));

CREATE TABLE sim_customer (
  id BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
  bank_id BIGINT NOT NULL REFERENCES bank(id),
  account_id BIGINT NOT NULL REFERENCES account(id),
  sim_run_id BIGINT NULL REFERENCES sim_run(id),
  generation_id BIGINT NULL REFERENCES customer_generation(id),
  ordinal INT NOT NULL CHECK (ordinal >= 0),
  segment TEXT NOT NULL CHECK (segment IN ('RETAIL','SME','CORPORATE')),
  opening_balance_minor BIGINT NOT NULL CHECK (opening_balance_minor > 0),
  network_degree INT NOT NULL CHECK (network_degree BETWEEN 1 AND 100),
  CONSTRAINT ux_sim_customer_account UNIQUE (account_id),
  CONSTRAINT ck_sim_customer_origin CHECK (num_nonnulls(sim_run_id, generation_id) = 1));
CREATE UNIQUE INDEX ux_sim_customer_run_ordinal ON sim_customer (sim_run_id, ordinal) WHERE sim_run_id IS NOT NULL;
CREATE UNIQUE INDEX ux_sim_customer_gen_ordinal ON sim_customer (generation_id, ordinal) WHERE generation_id IS NOT NULL;

-- Scenarios, generation records and customers are written once.
CREATE FUNCTION simulation_forbid_mutation() RETURNS trigger AS
$$
BEGIN
    RAISE EXCEPTION '% on % is forbidden: rows are immutable', TG_OP, TG_TABLE_NAME
        USING ERRCODE = '55000';
END;
$$ LANGUAGE plpgsql;

CREATE TRIGGER trg_scenario_immutable
    BEFORE UPDATE OR DELETE ON scenario
    FOR EACH ROW EXECUTE FUNCTION simulation_forbid_mutation();

CREATE TRIGGER trg_customer_generation_immutable
    BEFORE UPDATE OR DELETE ON customer_generation
    FOR EACH ROW EXECUTE FUNCTION simulation_forbid_mutation();

CREATE TRIGGER trg_sim_customer_immutable
    BEFORE UPDATE OR DELETE ON sim_customer
    FOR EACH ROW EXECUTE FUNCTION simulation_forbid_mutation();

-- Run lifecycle: QUEUED -> RUNNING -> COMPLETED | ERROR, and QUEUED | RUNNING -> ABORTED.
-- QUEUED -> ERROR is also legal: the switch to RUNNING lives in the setup transaction, so a failed
-- setup rolls back to QUEUED and must still be recordable as ERROR.
-- Terminal rows are frozen, the request is immutable and rows are never deleted.
CREATE FUNCTION sim_run_guard() RETURNS trigger AS
$$
BEGIN
    IF TG_OP = 'DELETE' THEN
        RAISE EXCEPTION 'sim_run rows cannot be deleted' USING ERRCODE = '55000';
    END IF;
    IF OLD.status IN ('COMPLETED', 'ABORTED', 'ERROR') THEN
        RAISE EXCEPTION 'sim_run % is %: terminal runs are immutable', OLD.id, OLD.status
            USING ERRCODE = '55000';
    END IF;
    IF NEW.scenario_id IS DISTINCT FROM OLD.scenario_id
       OR NEW.idempotency_key IS DISTINCT FROM OLD.idempotency_key
       OR NEW.request_sha256 IS DISTINCT FROM OLD.request_sha256
       OR NEW.seed IS DISTINCT FROM OLD.seed
       OR NEW.customer_count IS DISTINCT FROM OLD.customer_count
       OR NEW.duration_sim_seconds IS DISTINCT FROM OLD.duration_sim_seconds
       OR NEW.tick_sim_seconds IS DISTINCT FROM OLD.tick_sim_seconds
       OR NEW.params IS DISTINCT FROM OLD.params
       OR NEW.params_sha256 IS DISTINCT FROM OLD.params_sha256 THEN
        RAISE EXCEPTION 'sim_run immutable column changed for run %', OLD.id USING ERRCODE = '55000';
    END IF;
    IF OLD.bank_id IS NOT NULL AND NEW.bank_id IS DISTINCT FROM OLD.bank_id THEN
        RAISE EXCEPTION 'sim_run % already has a bank', OLD.id USING ERRCODE = '55000';
    END IF;
    IF NEW.status IS DISTINCT FROM OLD.status
       AND NOT ((OLD.status = 'QUEUED' AND NEW.status IN ('RUNNING', 'ABORTED', 'ERROR'))
            OR (OLD.status = 'RUNNING' AND NEW.status IN ('COMPLETED', 'ABORTED', 'ERROR'))) THEN
        RAISE EXCEPTION 'sim_run %: illegal status transition % -> %', OLD.id, OLD.status, NEW.status
            USING ERRCODE = '55000';
    END IF;
    RETURN NEW;
END;
$$ LANGUAGE plpgsql;

CREATE TRIGGER trg_sim_run_guard
    BEFORE UPDATE OR DELETE ON sim_run
    FOR EACH ROW EXECUTE FUNCTION sim_run_guard();
