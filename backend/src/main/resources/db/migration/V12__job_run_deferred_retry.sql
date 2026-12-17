-- Deferred retry of a scheduled run that failed on a temporary SITG error (DeferredRetries): the failed run is
-- FAILED_RETRYING, and the retry's own row (trigger RETRY) points back to it with retry_of.
ALTER TABLE job_run DROP CONSTRAINT job_run_status_check;
ALTER TABLE job_run ADD CONSTRAINT job_run_status_check
    CHECK (status IN ('RUNNING', 'SUCCESS', 'FAILED', 'DISPATCH_FAILED', 'STALE_SOURCE', 'ABORTED', 'FAILED_RETRYING'));
ALTER TABLE job_run ADD COLUMN retry_of BIGINT REFERENCES job_run (id) ON DELETE SET NULL;
CREATE INDEX job_run_retry_of_idx ON job_run (retry_of) WHERE retry_of IS NOT NULL;
