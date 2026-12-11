-- M3.3: withdrawal gate lever (D5). A fast default (PG11+), so no table rewrite. The bank_treasury guard trigger
-- deliberately does not cover this column: the gate opens and closes during a run.
ALTER TABLE bank_treasury
    ADD COLUMN withdrawal_gate_closed BOOLEAN NOT NULL DEFAULT false;
