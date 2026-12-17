package ch.perimetre.sitg;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.Mockito.after;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.HttpServerErrorException;

import ch.perimetre.job.DeferredRetries;
import ch.perimetre.job.HealthcheckPinger;
import ch.perimetre.job.JobRun.Status;
import ch.perimetre.job.JobRun.Trigger;
import ch.perimetre.job.JobRun.Counters;
import ch.perimetre.job.JobRunRepository;
import ch.perimetre.notification.NotificationDispatcher;
import ch.perimetre.notification.NotificationDispatcher.DispatchResult;

/**
 * The deferred retry of a scheduled dossier import, end to end on the real scheduler and job_run table, with a
 * 0.5 s delay instead of 45 min. Not @Transactional: the retry runs on a scheduler thread and must see the failed
 * run's committed row (retry_of references it). The rows written are deleted afterwards. SITG (SitgImporter), the
 * dispatcher and the pinger are mocked.
 */
@SpringBootTest(properties = { "FIREBASE_CREDENTIALS=", "HEALTHCHECK_PING_URL=", "perimetre.jobs.retry-delay=PT0.5S" })
class DeferredRetryIntegrationTest {

    private static final LocalDate YESTERDAY = LocalDate.now(ZoneOffset.UTC).minusDays(1);
    private static final SitgImporter.ImportResult OK =
            new SitgImporter.ImportResult(ImportMode.INCREMENTAL, 48, 9, 39, List.of(), YESTERDAY, 1);

    @MockitoBean
    SitgImporter importer;

    @MockitoBean
    HealthcheckPinger pinger;

    @MockitoBean
    NotificationDispatcher dispatcher;

    @Autowired
    ImportJob job;

    @Autowired
    DeferredRetries retries;

    @Autowired
    JobRunRepository runs;

    @Autowired
    JdbcClient jdbc;

    private long maxIdBefore;

    @BeforeEach
    void setUp() {
        maxIdBefore = jdbc.sql("SELECT coalesce(max(id), 0) FROM job_run").query(Long.class).single();
        when(dispatcher.dispatch(any())).thenReturn(DispatchResult.NONE);
    }

    @AfterEach
    void cleanUp() {
        retries.supersede(ImportJob.JOB);
        jdbc.sql("DELETE FROM job_run WHERE id > ?").param(maxIdBefore).update();
    }

    @Test
    void aTemporaryFailureLogsThenTheRetrySucceeds() {
        when(importer.run(ImportMode.INCREMENTAL)).thenThrow(unavailable()).thenReturn(OK);

        job.scheduledIncremental();

        // The check never sees /fail: /start, /log, then the retry's own /start and success.
        verify(pinger, timeout(10_000)).success(contains("(RETRY) SUCCESS"));
        InOrder order = inOrder(pinger);
        order.verify(pinger).start();
        order.verify(pinger).log(contains("FAILED_RETRYING"));
        order.verify(pinger).start();
        order.verify(pinger).success(contains("(RETRY) SUCCESS"));
        verify(pinger, never()).fail(anyString());

        List<Map<String, Object>> rows = newRows();
        assertThat(rows).hasSize(2);
        assertThat(rows.get(0)).containsEntry("trigger", "SCHEDULED").containsEntry("status", "FAILED_RETRYING")
                .containsEntry("retry_of", null);
        assertThat((String) rows.get(0).get("error_message")).contains("HTTP 503");
        assertThat(rows.get(1)).containsEntry("trigger", "RETRY").containsEntry("status", "SUCCESS")
                .containsEntry("retry_of", rows.get(0).get("id"));
        assertThat(retries.pendingAt(ImportJob.JOB)).isNull();
    }

    @Test
    void aRetryThatFailsAgainSendsFailAndIsNeverRetried() {
        when(importer.run(ImportMode.INCREMENTAL)).thenThrow(unavailable());

        job.scheduledIncremental();

        verify(pinger, timeout(10_000)).fail(contains("(RETRY) FAILED"));
        // Well past another delay: still two runs, no second deferred retry.
        verify(importer, after(1_500).times(2)).run(ImportMode.INCREMENTAL);
        InOrder order = inOrder(pinger);
        order.verify(pinger).start();
        order.verify(pinger).log(contains("FAILED_RETRYING"));
        order.verify(pinger).start();
        order.verify(pinger).fail(contains("(RETRY) FAILED"));
        verify(pinger, times(1)).log(anyString());

        List<Map<String, Object>> rows = newRows();
        assertThat(rows).hasSize(2);
        assertThat(rows.get(0)).containsEntry("status", "FAILED_RETRYING");
        assertThat(rows.get(1)).containsEntry("trigger", "RETRY").containsEntry("status", "FAILED")
                .containsEntry("retry_of", rows.get(0).get("id"));
    }

    @Test
    void aClientErrorFailsAtOnceWithoutRetry() {
        when(importer.run(ImportMode.INCREMENTAL)).thenThrow(HttpClientErrorException.create(HttpStatus.NOT_FOUND,
                "Not Found", new HttpHeaders(), new byte[0], StandardCharsets.UTF_8));

        job.scheduledIncremental();

        verify(pinger).fail(contains("(SCHEDULED) FAILED"));
        assertThat(retries.pendingAt(ImportJob.JOB)).isNull();
        verify(importer, after(1_500).times(1)).run(ImportMode.INCREMENTAL);
        verify(pinger, never()).log(anyString());
        assertThat(newRows()).singleElement().satisfies(r -> assertThat(r).containsEntry("status", "FAILED"));
    }

    @Test
    void theNextScheduledRunSupersedesAPendingRetry() {
        when(importer.run(ImportMode.INCREMENTAL)).thenThrow(unavailable()).thenReturn(OK);

        job.scheduledIncremental(); // fails: retry pending in 0.5 s
        job.scheduledIncremental(); // the next scheduled run comes first

        verify(importer, after(1_500).times(2)).run(ImportMode.INCREMENTAL);
        verify(pinger).success(contains("(SCHEDULED) SUCCESS"));
        verify(pinger, never()).success(contains("(RETRY)"));
        List<Map<String, Object>> rows = newRows();
        assertThat(rows).hasSize(2);
        assertThat(rows.get(0)).containsEntry("status", "FAILED");
        assertThat((String) rows.get(0).get("error_message"))
                .endsWith("(deferred retry superseded by the next scheduled run)");
        assertThat(rows.get(1)).containsEntry("trigger", "SCHEDULED").containsEntry("status", "SUCCESS");
    }

    @Test
    void aRestartLosesAPendingRetryAndSaysSo() {
        // A run left FAILED_RETRYING by a previous process (its retry lived in that process's memory)...
        long lost = runs.start("import-incremental", Trigger.SCHEDULED);
        runs.finish(lost, Status.FAILED, Counters.NONE, "HttpServerErrorException$ServiceUnavailable: HTTP 503");
        runs.markRetrying(List.of(lost));
        // ...and one whose retry did run: untouched.
        long retried = runs.start("parcelle-incremental", Trigger.SCHEDULED);
        runs.finish(retried, Status.FAILED, Counters.NONE, "timeout");
        runs.markRetrying(List.of(retried));
        long retry = runs.start("parcelle-incremental", Trigger.RETRY, retried);
        runs.finish(retry, Status.SUCCESS, Counters.NONE, null);

        assertThat(runs.markLostRetries()).containsExactly(lost); // what startup runs (ApplicationReadyEvent)

        assertThat(row(lost)).containsEntry("status", "FAILED")
                .containsEntry("error_message", "HttpServerErrorException$ServiceUnavailable: HTTP 503"
                        + " (deferred retry lost: the backend restarted)");
        assertThat(row(retried)).containsEntry("status", "FAILED_RETRYING");
        assertThat(retries.pendingAt(ImportJob.JOB)).isNull();
    }

    private static HttpServerErrorException unavailable() {
        return HttpServerErrorException.create(HttpStatus.SERVICE_UNAVAILABLE, "Service Unavailable",
                new HttpHeaders(), "<html><title>Maintenance</title></html>".getBytes(StandardCharsets.UTF_8),
                StandardCharsets.UTF_8);
    }

    private List<Map<String, Object>> newRows() {
        return jdbc.sql("SELECT * FROM job_run WHERE id > ? ORDER BY id").param(maxIdBefore).query().listOfRows();
    }

    private Map<String, Object> row(long id) {
        return jdbc.sql("SELECT * FROM job_run WHERE id = ?").param(id).query().singleRow();
    }
}
