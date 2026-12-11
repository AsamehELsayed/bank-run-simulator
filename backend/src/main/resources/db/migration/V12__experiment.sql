-- Experiments (owned by the simulation module): a batch of sim_runs over a parameter grid.

CREATE TABLE experiment (
  id BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
  scenario_id BIGINT NOT NULL REFERENCES scenario(id),
  idempotency_key TEXT NOT NULL CHECK (char_length(idempotency_key) BETWEEN 1 AND 255),
  request_sha256 CHAR(64) NOT NULL,
  spec JSONB NOT NULL,
  total_runs INT NOT NULL CHECK (total_runs BETWEEN 1 AND 200),
  status TEXT NOT NULL DEFAULT 'RUNNING' CHECK (status IN ('RUNNING','COMPLETED','ERROR','ABORTED')),
  created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
  finished_at TIMESTAMPTZ NULL,
  CONSTRAINT ux_experiment_idempotency_key UNIQUE (idempotency_key));

-- one experiment at a time
CREATE UNIQUE INDEX ux_experiment_one_running ON experiment (status) WHERE status = 'RUNNING';

CREATE TABLE experiment_run (
  experiment_id BIGINT NOT NULL REFERENCES experiment(id),
  sim_run_id BIGINT NOT NULL REFERENCES sim_run(id),
  cap_minor BIGINT NOT NULL CHECK (cap_minor >= 0),
  contagion_per_hour NUMERIC(9,6) NOT NULL,
  seed BIGINT NOT NULL,
  -- measured at t=0 of the run, in the scenario's currency
  uninsured_minor BIGINT NULL,
  deposits_minor BIGINT NULL,
  PRIMARY KEY (experiment_id, cap_minor, contagion_per_hour, seed),
  CONSTRAINT ux_experiment_run_sim_run UNIQUE (sim_run_id));
