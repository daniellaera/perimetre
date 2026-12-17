package ch.perimetre.sitg;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.nio.charset.StandardCharsets;
import java.sql.Date;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.client.HttpServerErrorException;

import ch.perimetre.job.HealthcheckPinger;
import ch.perimetre.job.JobRun.Trigger;
import ch.perimetre.notification.NotificationDispatcher;
import ch.perimetre.notification.NotificationDispatcher.DispatchResult;

/**
 * ImportJob writes one job_run row per run, SUCCESS, FAILED, DISPATCH_FAILED or STALE_SOURCE, served by
 * /admin/job-runs. SITG, the dispatcher and the healthchecks pinger are mocked; runs against the local DB like the other context tests, rolled back
 * afterwards.
 */
@SpringBootTest(properties = { "FIREBASE_CREDENTIALS=", "HEALTHCHECK_PING_URL=" })
@AutoConfigureMockMvc
@Transactional
class ImportJobRunTest {

    private static final LocalDate YESTERDAY = LocalDate.now(ZoneOffset.UTC).minusDays(1);

    @MockitoBean
    SitgImporter importer;

    @MockitoBean
    HealthcheckPinger pinger;

    @MockitoBean
    NotificationDispatcher dispatcher;

    @Autowired
    ImportJob job;

    @Autowired
    JdbcClient jdbc;

    @Autowired
    MockMvc mvc;

    @Autowired
    ch.perimetre.job.DeferredRetries retries;

    @BeforeEach
    void noPushes() {
        when(dispatcher.dispatch(any())).thenReturn(DispatchResult.NONE);
    }

    @Test
    void successWritesARowWithTheCounters() {
        when(importer.run(ImportMode.FULL))
                .thenReturn(new SitgImporter.ImportResult(ImportMode.FULL, 120, 20, 100, List.of(), YESTERDAY, 7));

        ImportJob.RunResult result = job.run(ImportMode.FULL, Trigger.MANUAL);

        Map<String, Object> row = row(result.jobRunId());
        assertThat(row).containsEntry("job_name", "import-full")
                .containsEntry("trigger", "MANUAL")
                .containsEntry("status", "SUCCESS")
                .containsEntry("fetched", 120)
                .containsEntry("changed", 0)
                .containsEntry("notified", 0)
                .containsEntry("pushes", 0)
                .containsEntry("fcm_errors", 0)
                .containsEntry("max_date_maj_sitg", Date.valueOf(YESTERDAY))
                .containsEntry("error_message", null);
        assertThat(row.get("finished_at")).isNotNull();
    }

    @Test
    void aFreshScheduledRunPingsSuccess() {
        when(importer.run(ImportMode.INCREMENTAL))
                .thenReturn(new SitgImporter.ImportResult(ImportMode.INCREMENTAL, 48, 9, 39, List.of(), YESTERDAY, 1));

        long id = job.run(ImportMode.INCREMENTAL, Trigger.SCHEDULED).jobRunId();

        assertThat(row(id)).containsEntry("status", "SUCCESS");
        verify(pinger).success(contains("SUCCESS"));
        verify(pinger, never()).fail(anyString());
    }

    @Test
    void aStaleSourceEndsStaleSourceAndPingsFail() {
        LocalDate fiveDaysAgo = LocalDate.now(ZoneOffset.UTC).minusDays(5);
        when(importer.run(ImportMode.INCREMENTAL))
                .thenReturn(new SitgImporter.ImportResult(ImportMode.INCREMENTAL, 30, 0, 30, List.of(), fiveDaysAgo, 1));

        long id = job.run(ImportMode.INCREMENTAL, Trigger.SCHEDULED).jobRunId();

        Map<String, Object> row = row(id);
        assertThat(row).containsEntry("status", "STALE_SOURCE")
                .containsEntry("fetched", 30)
                .containsEntry("max_date_maj_sitg", Date.valueOf(fiveDaysAgo));
        assertThat((String) row.get("error_message")).isEqualTo(
                "stale source: newest date_maj_2 " + fiveDaysAgo + " is older than 4 days");
        verify(pinger).fail(contains("STALE_SOURCE"));
        verify(pinger, never()).success(anyString());
    }

    @Test
    void anEmptyFetchIsAStaleSource() {
        when(importer.run(ImportMode.INCREMENTAL))
                .thenReturn(new SitgImporter.ImportResult(ImportMode.INCREMENTAL, 0, 0, 0, List.of(), null, 1));

        long id = job.run(ImportMode.INCREMENTAL, Trigger.MANUAL).jobRunId();

        assertThat(row(id)).containsEntry("status", "STALE_SOURCE").containsEntry("max_date_maj_sitg", null);
        verify(pinger, never()).fail(anyString()); // manual runs never ping
    }

    @Test
    void anEmptyFetchSaysSo() {
        when(importer.run(ImportMode.INCREMENTAL))
                .thenReturn(new SitgImporter.ImportResult(ImportMode.INCREMENTAL, 0, 0, 0, List.of(), null, 1));

        long id = job.run(ImportMode.INCREMENTAL, Trigger.SCHEDULED).jobRunId();

        assertThat((String) row(id).get("error_message")).isEqualTo(
                "stale source: the run fetched no dossier (none stamped in the window, or none readable)");
        verify(pinger).fail(contains("STALE_SOURCE"));
    }

    @Test
    void aManualRunAskedToPingReportsToTheHealthcheck() throws Exception {
        when(importer.run(ImportMode.INCREMENTAL))
                .thenReturn(new SitgImporter.ImportResult(ImportMode.INCREMENTAL, 48, 9, 39, List.of(), YESTERDAY, 1));

        mvc.perform(post("/admin/import").param("ping", "true")).andExpect(status().isOk());

        verify(pinger).start();
        verify(pinger).success(contains("(MANUAL) SUCCESS"));
    }

    @Test
    void aManualRunDoesNotPingByDefault() throws Exception {
        when(importer.run(ImportMode.INCREMENTAL))
                .thenReturn(new SitgImporter.ImportResult(ImportMode.INCREMENTAL, 48, 9, 39, List.of(), YESTERDAY, 1));

        mvc.perform(post("/admin/import")).andExpect(status().isOk());

        verify(pinger, never()).start();
        verify(pinger, never()).success(anyString());
    }

    @Test
    void aPushFailingForAnotherReasonThanItsTokenIsADispatchFailure() {
        when(importer.run(ImportMode.INCREMENTAL))
                .thenReturn(new SitgImporter.ImportResult(ImportMode.INCREMENTAL, 48, 9, 39, List.of(7L), YESTERDAY, 1));
        when(dispatcher.dispatch(List.of(7L))).thenReturn(new DispatchResult(2, 1, 1, 1));

        long id = job.run(ImportMode.INCREMENTAL, Trigger.SCHEDULED).jobRunId();

        Map<String, Object> row = row(id);
        assertThat(row).containsEntry("status", "DISPATCH_FAILED").containsEntry("fcm_errors", 1);
        assertThat((String) row.get("error_message")).startsWith("1 push(es) failed for another reason than an invalid token");
        verify(pinger).fail(contains("DISPATCH_FAILED"));
    }

    @Test
    void anInvalidTokenAloneIsNotAFailure() {
        when(importer.run(ImportMode.INCREMENTAL))
                .thenReturn(new SitgImporter.ImportResult(ImportMode.INCREMENTAL, 48, 9, 39, List.of(7L), YESTERDAY, 1));
        when(dispatcher.dispatch(List.of(7L))).thenReturn(new DispatchResult(2, 1, 1, 0));

        long id = job.run(ImportMode.INCREMENTAL, Trigger.SCHEDULED).jobRunId();

        assertThat(row(id)).containsEntry("status", "SUCCESS").containsEntry("fcm_errors", 1);
        verify(pinger).success(contains("SUCCESS"));
    }

    @Test
    void failureWritesAFailedRow() {
        when(importer.run(ImportMode.INCREMENTAL)).thenThrow(new IllegalStateException("SITG down"));

        assertThatThrownBy(() -> job.run(ImportMode.INCREMENTAL, Trigger.SCHEDULED)).hasMessage("SITG down");

        Map<String, Object> row = row(jdbc.sql("SELECT max(id) FROM job_run").query(Long.class).single());
        assertThat(row).containsEntry("job_name", "import-incremental")
                .containsEntry("trigger", "SCHEDULED")
                .containsEntry("status", "FAILED")
                .containsEntry("fetched", null)
                .containsEntry("changed", null);
        assertThat((String) row.get("error_message")).contains("SITG down");
        assertThat(row.get("finished_at")).isNotNull();
    }

    @Test
    void sitgInMaintenanceGetsAShortReasonAndADeferredRetry() {
        // 2026-12-17: SITG answered 503 with a maintenance page; the whole page went into the /fail ping and
        // healthchecks.io refused it (413). The row and the ping now carry the status line only, and a scheduled run
        // failing on such a temporary error ends FAILED_RETRYING with a /log ping (DeferredRetryIntegrationTest
        // follows the retry itself).
        String page = SitgClientRetryTest.MAINTENANCE_PAGE;
        when(importer.run(ImportMode.INCREMENTAL)).thenThrow(HttpServerErrorException.create(
                "503 Service Unavailable: \"" + page + "\"", HttpStatus.SERVICE_UNAVAILABLE, "Service Unavailable",
                new HttpHeaders(), page.getBytes(StandardCharsets.UTF_8), StandardCharsets.UTF_8));

        assertThatThrownBy(() -> job.run(ImportMode.INCREMENTAL, Trigger.SCHEDULED))
                .isInstanceOf(HttpServerErrorException.ServiceUnavailable.class);

        String reason = "HttpServerErrorException$ServiceUnavailable: HTTP 503 Service Unavailable (page \"Maintenance\")";
        Map<String, Object> row = row(jdbc.sql("SELECT max(id) FROM job_run").query(Long.class).single());
        assertThat(row).containsEntry("status", "FAILED_RETRYING").containsEntry("error_message", reason);
        verify(pinger).start();
        org.mockito.ArgumentCaptor<String> body = org.mockito.ArgumentCaptor.forClass(String.class);
        verify(pinger).log(body.capture());
        assertThat(body.getValue()).contains("import-incremental (SCHEDULED) FAILED_RETRYING")
                .contains(" error=" + reason + " retry_at=").hasSizeLessThan(400);
        verify(pinger, never()).fail(anyString());
        verify(pinger, never()).success(anyString());
        retries.supersede(ImportJob.JOB); // drop the pending retry (45 min) of this rolled-back run
    }

    @Test
    void aManualRunFailingOnATemporaryErrorIsNotRetried() {
        when(importer.run(ImportMode.INCREMENTAL)).thenThrow(HttpServerErrorException.create(
                HttpStatus.SERVICE_UNAVAILABLE, "Service Unavailable", new HttpHeaders(), new byte[0],
                StandardCharsets.UTF_8));

        assertThatThrownBy(() -> job.run(ImportMode.INCREMENTAL, Trigger.MANUAL, true))
                .isInstanceOf(HttpServerErrorException.class);

        assertThat(row(jdbc.sql("SELECT max(id) FROM job_run").query(Long.class).single()))
                .containsEntry("status", "FAILED");
        verify(pinger).fail(contains("(MANUAL) FAILED"));
        assertThat(retries.pendingAt(ImportJob.JOB)).isNull();
    }

    @Test
    void anErrorStillEndsTheRowAndPingsFail() {
        // Not a RuntimeException: the old catch let it through without a /fail ping or a finished row.
        when(importer.run(ImportMode.INCREMENTAL)).thenThrow(new NoClassDefFoundError("ch/perimetre/Missing"));

        assertThatThrownBy(() -> job.run(ImportMode.INCREMENTAL, Trigger.SCHEDULED))
                .isInstanceOf(NoClassDefFoundError.class);

        Map<String, Object> row = row(jdbc.sql("SELECT max(id) FROM job_run").query(Long.class).single());
        assertThat(row).containsEntry("status", "FAILED")
                .containsEntry("error_message", "java.lang.NoClassDefFoundError: ch/perimetre/Missing");
        assertThat(row.get("finished_at")).isNotNull();
        verify(pinger).fail(contains("NoClassDefFoundError"));
    }

    @Test
    void jobRunsNewestFirst() throws Exception {
        when(importer.run(ImportMode.INCREMENTAL))
                .thenReturn(new SitgImporter.ImportResult(ImportMode.INCREMENTAL, 5, 1, 4, List.of(), YESTERDAY, 1));
        long first = job.run(ImportMode.INCREMENTAL, Trigger.MANUAL).jobRunId();
        long second = job.run(ImportMode.INCREMENTAL, Trigger.MANUAL).jobRunId();

        mvc.perform(get("/admin/job-runs").param("limit", "2"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(2))
                .andExpect(jsonPath("$[0].id").value(second))
                .andExpect(jsonPath("$[1].id").value(first))
                .andExpect(jsonPath("$[0].job_name").value("import-incremental"))
                .andExpect(jsonPath("$[0].fcm_errors").value(0))
                .andExpect(jsonPath("$[0].max_date_maj_sitg").value(YESTERDAY.toString()))
                .andExpect(jsonPath("$[0].duration_ms").isNumber());
        mvc.perform(get("/admin/job-runs").param("limit", "0")).andExpect(status().isBadRequest());
    }

    private Map<String, Object> row(long id) {
        return jdbc.sql("SELECT * FROM job_run WHERE id = ?").param(id).query().singleRow();
    }
}
