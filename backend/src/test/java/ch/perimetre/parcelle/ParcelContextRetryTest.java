package ch.perimetre.parcelle;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.after;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.net.ConnectException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.HttpServerErrorException;
import org.springframework.web.client.ResourceAccessException;

import ch.perimetre.job.DeferredRetries;
import ch.perimetre.job.HealthcheckPinger;
import ch.perimetre.job.JobRun.Trigger;
import ch.perimetre.job.JobRunRepository;
import ch.perimetre.sitg.ImportMode;

/**
 * The deferred retry in the parcel and parcel-context jobs: importers, the job_run repository and the pinger are
 * mocked; the scheduler is real, with a 200 ms delay instead of 45 min.
 */
class ParcelContextRetryTest {

    private final JobRunRepository runs = mock(JobRunRepository.class);
    private final HealthcheckPinger pinger = mock(HealthcheckPinger.class);
    private final ThreadPoolTaskScheduler scheduler = new ThreadPoolTaskScheduler();
    private DeferredRetries retries;

    @BeforeEach
    void setUp() {
        scheduler.initialize();
        retries = new DeferredRetries(scheduler, runs, Duration.ofMillis(200));
        AtomicLong ids = new AtomicLong();
        when(runs.start(anyString(), any(), any())).thenAnswer(inv -> ids.incrementAndGet());
    }

    @AfterEach
    void tearDown() {
        scheduler.shutdown();
    }

    // ---- parcels -------------------------------------------------------------------------------------------

    @Test
    void parcels_aTemporaryFailureLogsThenTheRetrySucceeds() {
        ParcelleImporter importer = parcelImporter();
        when(importer.run(ImportMode.INCREMENTAL)).thenThrow(unavailable())
                .thenReturn(new ParcelleImporter.ImportResult(ImportMode.INCREMENTAL, 36, 29, 0, 13, null, 1));

        new ParcelleJob(importer, runs, pinger, retries).runScheduled(ImportMode.INCREMENTAL);

        verify(pinger, timeout(5_000)).success(contains("parcelle-incremental (RETRY) SUCCESS"));
        InOrder order = inOrder(pinger);
        order.verify(pinger).start();
        order.verify(pinger).log(contains("FAILED_RETRYING"));
        order.verify(pinger).start();
        order.verify(pinger).success(anyString());
        verify(pinger, never()).fail(anyString());
        verify(runs).markRetrying(List.of(1L));
        verify(runs).start("parcelle-incremental", Trigger.RETRY, 1L);
    }

    @Test
    void parcels_aClientErrorFailsAtOnceWithoutRetry() {
        ParcelleImporter importer = parcelImporter();
        when(importer.run(ImportMode.INCREMENTAL)).thenThrow(HttpClientErrorException.create(HttpStatus.BAD_REQUEST,
                "Bad Request", new HttpHeaders(), new byte[0], StandardCharsets.UTF_8));

        new ParcelleJob(importer, runs, pinger, retries).runScheduled(ImportMode.INCREMENTAL);

        verify(pinger).fail(contains("(SCHEDULED) FAILED"));
        verify(importer, after(600).times(1)).run(ImportMode.INCREMENTAL);
        verify(pinger, never()).log(anyString());
        verify(runs, never()).markRetrying(anyList());
    }

    @Test
    void parcels_aRetryThatFailsAgainSendsFail() {
        ParcelleImporter importer = parcelImporter();
        when(importer.run(ImportMode.INCREMENTAL)).thenThrow(new ResourceAccessException("I/O error",
                new ConnectException("Connection refused")));

        new ParcelleJob(importer, runs, pinger, retries).runScheduled(ImportMode.INCREMENTAL);

        verify(pinger, timeout(5_000)).fail(contains("parcelle-incremental (RETRY) FAILED"));
        verify(importer, after(600).times(2)).run(ImportMode.INCREMENTAL);
        verify(pinger, times(1)).log(anyString());
    }

    // ---- parcel context ------------------------------------------------------------------------------------

    @Test
    void context_aTemporaryFailureLogsThenTheRetrySucceeds() {
        LayerImporter batiments = layer("batiment", "CAD_BATIMENT_HORSOL", true);
        when(batiments.run(ImportMode.INCREMENTAL)).thenThrow(unavailable()).thenReturn(result(ImportMode.INCREMENTAL));

        new ContexteJob(List.of(batiments), runs, pinger, retries).runScheduled(ImportMode.INCREMENTAL);

        verify(pinger, timeout(5_000)).success(contains("(RETRY) SUCCESS"));
        InOrder order = inOrder(pinger);
        order.verify(pinger).start();
        order.verify(pinger).log(contains("FAILED_RETRYING"));
        order.verify(pinger).start();
        order.verify(pinger).success(anyString());
        verify(pinger, never()).fail(anyString());
        verify(runs).start("batiment-incremental", Trigger.RETRY, 1L);
    }

    @Test
    void context_onlyTheLayersThatFailedAreRetried() {
        LayerImporter batiments = layer("batiment", "CAD_BATIMENT_HORSOL", true);
        LayerImporter adresses = layer("adresse", "CAD_ADRESSE", false);
        when(batiments.run(ImportMode.FULL)).thenReturn(result(ImportMode.FULL));
        when(adresses.run(ImportMode.FULL)).thenThrow(unavailable()).thenReturn(result(ImportMode.FULL));

        new ContexteJob(List.of(batiments, adresses), runs, pinger, retries).runScheduled(ImportMode.FULL);

        verify(pinger, timeout(5_000)).success(contains("(RETRY) SUCCESS"));
        verify(batiments, times(1)).run(ImportMode.FULL);
        verify(adresses, times(2)).run(ImportMode.FULL);
        verify(runs).start(eq("adresse-full"), eq(Trigger.RETRY), eq(2L)); // run 1 = buildings, run 2 = addresses
        verify(runs, never()).start(eq("batiment-full"), eq(Trigger.RETRY), any());
        verify(pinger, never()).fail(anyString());
    }

    @Test
    void context_aDataErrorInAnyLayerFailsAtOnceWithoutRetry() {
        LayerImporter batiments = layer("batiment", "CAD_BATIMENT_HORSOL", true);
        LayerImporter adresses = layer("adresse", "CAD_ADRESSE", false);
        when(batiments.run(ImportMode.FULL)).thenThrow(unavailable());
        when(adresses.run(ImportMode.FULL)).thenThrow(new IllegalStateException("refused: below 90% of the stored rows"));

        new ContexteJob(List.of(batiments, adresses), runs, pinger, retries).runScheduled(ImportMode.FULL);

        verify(pinger).fail(contains("refused: below 90%"));
        verify(pinger, never()).log(anyString());
        verify(adresses, after(600).times(1)).run(ImportMode.FULL);
        verify(batiments, times(1)).run(ImportMode.FULL);
        verify(runs, never()).start(anyString(), eq(Trigger.RETRY), any());
    }

    @Test
    void context_aManualPingedRunIsNeverRetried() {
        LayerImporter batiments = layer("batiment", "CAD_BATIMENT_HORSOL", true);
        when(batiments.run(ImportMode.INCREMENTAL)).thenThrow(unavailable());
        ContexteJob job = new ContexteJob(List.of(batiments), runs, pinger, retries);

        org.assertj.core.api.Assertions.assertThatThrownBy(
                () -> job.runPinged(List.of(batiments), ImportMode.INCREMENTAL, Trigger.MANUAL, java.util.Map.of()))
                .isInstanceOf(HttpServerErrorException.class);

        verify(pinger).fail(contains("(MANUAL) FAILED"));
        verify(runs).start(eq("batiment-incremental"), eq(Trigger.MANUAL), isNull());
        verify(batiments, after(600).times(1)).run(ImportMode.INCREMENTAL);
    }

    private static ParcelleImporter parcelImporter() {
        ParcelleImporter importer = mock(ParcelleImporter.class);
        when(importer.effectiveMode(any())).thenAnswer(inv -> inv.getArgument(0));
        return importer;
    }

    private static LayerImporter layer(String jobName, String source, boolean incremental) {
        LayerImporter importer = mock(LayerImporter.class);
        when(importer.jobName()).thenReturn(jobName);
        when(importer.source()).thenReturn(source);
        when(importer.supportsIncremental()).thenReturn(incremental);
        when(importer.effectiveMode(any())).thenAnswer(inv -> incremental ? inv.getArgument(0) : ImportMode.FULL);
        return importer;
    }

    private static LayerImporter.Result result(ImportMode mode) {
        return new LayerImporter.Result(mode, 18, 17, 0, null, 1);
    }

    private static HttpServerErrorException unavailable() {
        return HttpServerErrorException.create(HttpStatus.SERVICE_UNAVAILABLE, "Service Unavailable",
                new HttpHeaders(), new byte[0], StandardCharsets.UTF_8);
    }
}
