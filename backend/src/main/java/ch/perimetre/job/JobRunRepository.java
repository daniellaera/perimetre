package ch.perimetre.job;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.Collection;
import java.util.List;
import java.util.Map;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import ch.perimetre.job.JobRun.Counters;
import ch.perimetre.job.JobRun.Status;
import ch.perimetre.job.JobRun.Trigger;

@Repository
public class JobRunRepository {

    private static final Logger log = LoggerFactory.getLogger(JobRunRepository.class);
    private static final int MAX_ERROR_LENGTH = 2000;

    private final JdbcClient jdbc;

    JobRunRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /** Inserts a RUNNING row and returns its id. */
    public long start(String jobName, Trigger trigger) {
        return start(jobName, trigger, null);
    }

    /** Inserts a RUNNING row and returns its id; {@code retryOf} = the failed run a deferred retry repeats. */
    public long start(String jobName, Trigger trigger, Long retryOf) {
        return jdbc.sql("INSERT INTO job_run (job_name, trigger, status, retry_of) VALUES (?, ?, 'RUNNING', ?) RETURNING id")
                .params(jobName, trigger.name(), retryOf)
                .query(Long.class)
                .single();
    }

    /** FAILED → FAILED_RETRYING: a deferred retry was scheduled for these runs. */
    public void markRetrying(Collection<Long> ids) {
        if (!ids.isEmpty()) {
            jdbc.sql("UPDATE job_run SET status = 'FAILED_RETRYING' WHERE id = ANY(CAST(:ids AS bigint[]))")
                    .param("ids", ids.toArray(Long[]::new)).update();
        }
    }

    /** FAILED_RETRYING → FAILED, saying why the retry did not run (superseded by a scheduled run...). */
    public void retryDropped(Collection<Long> ids, String why) {
        if (!ids.isEmpty()) {
            jdbc.sql("""
                    UPDATE job_run SET status = 'FAILED', error_message = left(error_message || ' (' || :why || ')', 2000)
                    WHERE id = ANY(CAST(:ids AS bigint[])) AND status = 'FAILED_RETRYING'""")
                    .param("why", why).param("ids", ids.toArray(Long[]::new)).update();
        }
    }

    public void finish(long id, Status status, Counters counters, String errorMessage) {
        jdbc.sql("""
                UPDATE job_run SET finished_at = now(), status = ?, fetched = ?, changed = ?, notified = ?,
                       pushes = ?, fcm_errors = ?, max_date_maj_sitg = ?, error_message = ?
                WHERE id = ?""")
                .params(status.name(), counters.fetched(), counters.changed(), counters.notified(),
                        counters.pushes(), counters.fcmErrors(), counters.maxDateMajSitg(), truncate(errorMessage), id)
                .update();
    }

    /** Newest first. */
    public List<JobRun> latest(int limit) {
        return jdbc.sql("""
                SELECT *, (extract(epoch FROM finished_at - started_at) * 1000)::bigint AS duration_ms
                FROM job_run ORDER BY started_at DESC, id DESC LIMIT ?""")
                .param(limit)
                .query(JobRunRepository::map)
                .list();
    }

    /**
     * Runs are in-process (one backend), so a RUNNING row at startup was cut off by a restart or a crash: it becomes
     * ABORTED. Its healthchecks.io {@code /start} got no end ping; the check goes DOWN after its grace period.
     */
    @EventListener(ApplicationReadyEvent.class)
    public int markAborted() {
        int rows = jdbc.sql("""
                UPDATE job_run SET status = 'ABORTED', finished_at = now(),
                       error_message = 'aborted: the backend stopped during the run'
                WHERE status = 'RUNNING'""")
                .update();
        if (rows > 0) {
            log.warn("Marked {} job_run row(s) left RUNNING by a restart as ABORTED", rows);
        }
        return rows;
    }

    /**
     * Deferred retries live in memory: a FAILED_RETRYING row that no retry row points to was waiting for a retry
     * that a restart wiped out. It becomes FAILED, with a WARN per run; the next scheduled run catches up (3-day
     * overlap). Returns the ids.
     */
    @EventListener(ApplicationReadyEvent.class)
    public List<Long> markLostRetries() {
        List<Map<String, Object>> lost = jdbc.sql("""
                UPDATE job_run j SET status = 'FAILED',
                       error_message = left(error_message || ' (deferred retry lost: the backend restarted)', 2000)
                WHERE status = 'FAILED_RETRYING' AND NOT EXISTS (SELECT 1 FROM job_run r WHERE r.retry_of = j.id)
                RETURNING id, job_name, started_at""")
                .query().listOfRows();
        for (Map<String, Object> row : lost) {
            log.warn("Deferred retry of job_run {} {} (started {}) was pending and is lost: the backend restarted;"
                    + " the next scheduled run catches up", row.get("id"), row.get("job_name"), row.get("started_at"));
        }
        return lost.stream().map(row -> ((Number) row.get("id")).longValue()).toList();
    }

    private static JobRun map(ResultSet rs, int rowNum) throws SQLException {
        return new JobRun(
                rs.getLong("id"),
                rs.getString("job_name"),
                Trigger.valueOf(rs.getString("trigger")),
                rs.getObject("started_at", OffsetDateTime.class),
                rs.getObject("finished_at", OffsetDateTime.class),
                rs.getObject("duration_ms", Long.class),
                Status.valueOf(rs.getString("status")),
                rs.getObject("fetched", Integer.class),
                rs.getObject("changed", Integer.class),
                rs.getObject("notified", Integer.class),
                rs.getObject("pushes", Integer.class),
                rs.getObject("fcm_errors", Integer.class),
                rs.getObject("max_date_maj_sitg", LocalDate.class),
                rs.getString("error_message"),
                rs.getObject("retry_of", Long.class));
    }

    private static String truncate(String value) {
        return value == null || value.length() <= MAX_ERROR_LENGTH ? value : value.substring(0, MAX_ERROR_LENGTH);
    }
}
