package ch.perimetre.job;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Map;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;
import org.springframework.transaction.annotation.Transactional;

/** Startup handling of runs cut off by a restart, and the scheduler's thread pool. Rolled back. */
@SpringBootTest(properties = { "FIREBASE_CREDENTIALS=", "HEALTHCHECK_PING_URL=" })
@Transactional
class JobRobustnessIntegrationTest {

    @Autowired
    JobRunRepository runs;

    @Autowired
    JdbcClient jdbc;

    @Autowired
    ThreadPoolTaskScheduler scheduler;

    @Test
    void aRunLeftRunningAtStartupBecomesAborted() {
        long id = runs.start("import-incremental", JobRun.Trigger.SCHEDULED);

        assertThat(runs.markAborted()).isGreaterThanOrEqualTo(1);

        Map<String, Object> row = jdbc.sql("SELECT * FROM job_run WHERE id = ?").param(id).query().singleRow();
        assertThat(row).containsEntry("status", "ABORTED")
                .containsEntry("error_message", "aborted: the backend stopped during the run");
        assertThat(row.get("finished_at")).isNotNull();
        assertThat(runs.latest(200)).anySatisfy(r -> assertThat(r.status()).isEqualTo(JobRun.Status.ABORTED));
    }

    @Test
    void theSchedulerHasMoreThanOneThread() {
        // One thread let a stuck run hold back every other job of the morning.
        assertThat(scheduler.getScheduledThreadPoolExecutor().getCorePoolSize()).isEqualTo(3);
    }
}
