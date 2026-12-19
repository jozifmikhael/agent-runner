ALTER TABLE runs ADD COLUMN retry_of uuid CONSTRAINT fk_runs_retry_of REFERENCES runs(id);
