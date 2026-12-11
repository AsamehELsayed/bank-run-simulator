-- Metrics module: one row per snapshot of a simulation run. Append-only.
CREATE TABLE metric_snapshot (
  sim_run_id BIGINT NOT NULL REFERENCES sim_run(id),
  sim_time BIGINT NOT NULL CHECK (sim_time >= 0),
  currency CHAR(3) NOT NULL,
  bank_status TEXT NOT NULL CHECK (bank_status IN ('OPERATING','FAILED')),
  deposits_minor BIGINT NOT NULL,
  insured_deposits_minor BIGINT NOT NULL,
  uninsured_deposits_minor BIGINT NOT NULL,
  cash_minor BIGINT NOT NULL,
  hqla_l1_minor BIGINT NOT NULL,
  hqla_l2a_minor BIGINT NOT NULL,
  loans_minor BIGINT NOT NULL,
  cb_borrowing_minor BIGINT NOT NULL,
  realized_losses_minor BIGINT NOT NULL,
  equity_minor BIGINT NOT NULL,
  hqla_after_haircut_minor BIGINT NOT NULL,
  lcr NUMERIC(24,6) NULL,  -- unbounded ratio (HQLA over tiny outflows); bounded rates stay NUMERIC(9,6)
  lcr_compliant BOOLEAN NOT NULL,
  survival_horizon_hours INT NOT NULL CHECK (survival_horizon_hours BETWEEN 0 AND 720),
  outflow_share NUMERIC(9,6) NOT NULL CHECK (outflow_share BETWEEN 0 AND 1),
  outflow_minor_since_last BIGINT NOT NULL CHECK (outflow_minor_since_last >= 0),
  withdrawals_settled_total BIGINT NOT NULL,
  queue_len INT NOT NULL CHECK (queue_len >= 0),
  panic_share NUMERIC(9,6) NOT NULL CHECK (panic_share BETWEEN 0 AND 1),
  gate_closed BOOLEAN NOT NULL,
  cb_facility_enabled BOOLEAN NOT NULL,
  PRIMARY KEY (sim_run_id, sim_time)
);

CREATE FUNCTION metrics_forbid_mutation() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
  RAISE EXCEPTION 'metric_snapshot is append-only' USING ERRCODE = '55000';
END;
$$;

CREATE TRIGGER metric_snapshot_append_only
  BEFORE UPDATE OR DELETE ON metric_snapshot
  FOR EACH ROW EXECUTE FUNCTION metrics_forbid_mutation();
