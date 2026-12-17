-- ABORTED: a run found RUNNING at startup, i.e. cut off by a restart (or a crash) of the backend, told apart from a
-- run that ended FAILED by itself. Existing rows keep their status (before V11 such runs were marked FAILED with
-- error_message 'interrupted: the backend stopped during the run').
ALTER TABLE job_run DROP CONSTRAINT job_run_status_check;
ALTER TABLE job_run ADD CONSTRAINT job_run_status_check
    CHECK (status IN ('RUNNING', 'SUCCESS', 'FAILED', 'DISPATCH_FAILED', 'STALE_SOURCE', 'ABORTED'));
