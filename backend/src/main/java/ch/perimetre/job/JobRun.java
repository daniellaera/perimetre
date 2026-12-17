package ch.perimetre.job;

import java.time.LocalDate;
import java.time.OffsetDateTime;

import tools.jackson.databind.PropertyNamingStrategies;
import tools.jackson.databind.annotation.JsonNaming;

/**
 * A {@code job_run} row, as served by {@code GET /admin/job-runs}. Counters are null on FAILED runs;
 * {@code maxDateMajSitg} is the newest {@code date_maj_2} the run fetched (source freshness).
 */
@JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
public record JobRun(
        long id,
        String jobName,
        Trigger trigger,
        OffsetDateTime startedAt,
        OffsetDateTime finishedAt,
        Long durationMs,
        Status status,
        Integer fetched,
        Integer changed,
        Integer notified,
        Integer pushes,
        Integer fcmErrors,
        LocalDate maxDateMajSitg,
        String errorMessage,
        Long retryOf) {

    public enum Trigger {
        // RETRY: the deferred retry of a scheduled run that failed on a temporary error (retry_of = that run).
        SCHEDULED, MANUAL, RETRY
    }

    public enum Status {
        // STALE_SOURCE: the run completed, but the newest date_maj_2 it fetched is older than 4 days.
        // ABORTED: found RUNNING at startup (the backend stopped during the run, V11).
        // FAILED_RETRYING: failed on a temporary error, a deferred retry was scheduled (V12); the retry's own row
        // points back with retry_of. Becomes FAILED when the retry is superseded or lost by a restart.
        RUNNING, SUCCESS, FAILED, DISPATCH_FAILED, STALE_SOURCE, ABORTED, FAILED_RETRYING
    }

    /** What a finished run counted and the newest date_maj_2 it saw; all null when the import itself failed. */
    public record Counters(Integer fetched, Integer changed, Integer notified, Integer pushes, Integer fcmErrors,
            LocalDate maxDateMajSitg) {

        public static final Counters NONE = new Counters(null, null, null, null, null, null);
    }
}
