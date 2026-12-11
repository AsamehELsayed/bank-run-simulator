-- Every amount carries its currency: experiment_run holds cap, uninsured and deposit amounts.

ALTER TABLE experiment_run ADD COLUMN currency CHAR(3);

UPDATE experiment_run e SET currency = x.spec->>'currency' FROM experiment x WHERE x.id = e.experiment_id;

ALTER TABLE experiment_run ALTER COLUMN currency SET NOT NULL;
