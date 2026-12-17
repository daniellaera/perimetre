package ch.perimetre.parcelle;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.locks.ReentrantLock;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.web.bind.annotation.ResponseStatus;

import ch.perimetre.job.DeferredRetries;
import ch.perimetre.job.Failures;
import ch.perimetre.job.HealthcheckPinger;
import ch.perimetre.job.JobRun.Counters;
import ch.perimetre.job.JobRun.Status;
import ch.perimetre.job.JobRun.Trigger;
import ch.perimetre.job.JobRunRepository;
import ch.perimetre.job.RunDeadline;
import ch.perimetre.job.RunPings;
import ch.perimetre.sitg.ImportMode;

/**
 * Parcel import, scheduled like the dossier one: a daily incremental and a weekly full, serialised by an
 * in-process lock, one {@code job_run} row per run ({@code parcelle-incremental} / {@code parcelle-full}:
 * {@code fetched} = parcels fetched, {@code changed} = parcels inserted, modified or removed,
 * {@code max_date_maj_sitg} = newest DATEDT; {@code notified}, {@code pushes}, {@code fcm_errors} = 0).
 * Scheduled runs ping their own healthchecks.io check, env PARCELLE_HEALTHCHECK_PING_URL (unset = no-op).
 * There is no staleness alarm: unlike dossiers, parcels are not stamped every day. Like the dossier import, every
 * run has a {@link RunDeadline} and a pinging run always ends with a success or {@code /fail} ping ({@link RunPings}),
 * or {@code /log} when a scheduled run failed on a temporary error and gets its one deferred retry
 * ({@link DeferredRetries}).
 */
@Component
class ParcelleJob {

    private static final Logger log = LoggerFactory.getLogger(ParcelleJob.class);
    private static final String ZONE = "Europe/Zurich";
    /** This job's key for {@link DeferredRetries}. */
    static final String JOB = "parcelle";

    private final ParcelleImporter importer;
    private final JobRunRepository runs;
    private final HealthcheckPinger pinger;
    private final DeferredRetries retries;
    private final ReentrantLock lock = new ReentrantLock();

    @Autowired
    ParcelleJob(ParcelleImporter importer, JobRunRepository runs,
            @Value("${PARCELLE_HEALTHCHECK_PING_URL:}") String pingUrl, DeferredRetries retries) {
        this(importer, runs, HealthcheckPinger.forUrl(pingUrl, "PARCELLE_HEALTHCHECK_PING_URL"), retries);
    }

    /** For tests: any pinger. */
    ParcelleJob(ParcelleImporter importer, JobRunRepository runs, HealthcheckPinger pinger, DeferredRetries retries) {
        this.importer = importer;
        this.runs = runs;
        this.pinger = pinger;
        this.retries = retries;
    }

    record RunResult(long jobRunId, ImportMode mode, long fetched, long changed, long removed, long relinked,
            long durationMs) {
    }

    @ResponseStatus(HttpStatus.CONFLICT)
    static class AlreadyRunningException extends RuntimeException {
        AlreadyRunningException() {
            super("a parcel import is already running");
        }
    }

    // Crons in application.yml (env PARCELLE_INCREMENTAL_CRON / PARCELLE_FULL_CRON); the zone is fixed here
    // (ScheduledZoneTest). Both run after the dossier imports of the same morning.
    @Scheduled(cron = "${perimetre.parcelle.incremental-cron}", zone = ZONE)
    void scheduledIncremental() {
        runScheduled(ImportMode.INCREMENTAL);
    }

    @Scheduled(cron = "${perimetre.parcelle.full-cron}", zone = ZONE)
    void scheduledFull() {
        runScheduled(ImportMode.FULL);
    }

    /** Pings PARCELLE_HEALTHCHECK_PING_URL for scheduled runs only. */
    RunResult run(ImportMode mode, Trigger trigger) {
        return run(mode, trigger, trigger == Trigger.SCHEDULED);
    }

    /** With {@code ping}, a manual run reports to the check like a scheduled one (to turn it green after a fix). */
    RunResult run(ImportMode mode, Trigger trigger, boolean ping) {
        return run(mode, trigger, ping, null);
    }

    private RunResult run(ImportMode mode, Trigger trigger, boolean ping, Long retryOf) {
        if (!lock.tryLock()) {
            throw new AlreadyRunningException();
        }
        try {
            return runLocked(mode, trigger, ping, retryOf);
        } finally {
            lock.unlock();
        }
    }

    private RunResult runLocked(ImportMode requested, Trigger trigger, boolean ping, Long retryOf) {
        try (RunPings pings = RunPings.start(pinger, ping);
                RunDeadline deadline = RunDeadline.start(RunDeadline.DEFAULT)) {
            return runReporting(requested, trigger, pings, retryOf);
        }
    }

    private RunResult runReporting(ImportMode requested, Trigger trigger, RunPings pings, Long retryOf) {
        long start = System.nanoTime();
        Long runId = null;
        String jobName = "parcelle-" + requested.name().toLowerCase(Locale.ROOT);
        try {
            // The very first run is full whatever was asked: the job_run row names the mode that really runs.
            ImportMode mode = importer.effectiveMode(requested);
            jobName = "parcelle-" + mode.name().toLowerCase(Locale.ROOT);
            runId = runs.start(jobName, trigger, retryOf);
            ParcelleImporter.ImportResult r = importer.run(mode);
            Counters counters = new Counters(Math.toIntExact(r.fetched()), Math.toIntExact(r.changed()), 0, 0, 0,
                    r.maxDateMut());
            runs.finish(runId, Status.SUCCESS, counters, null);
            long durationMs = elapsedMs(start);
            String summary = "Job run %s %s (%s) SUCCESS: fetched=%d changed=%d removed=%d relinked=%d max_date_mut=%s durationMs=%d"
                    .formatted(runId, jobName, trigger, r.fetched(), r.changed(), r.removed(), r.relinked(),
                            r.maxDateMut(), durationMs);
            log.info(summary);
            pings.success(summary);
            return new RunResult(runId, r.mode(), r.fetched(), r.changed(), r.removed(), r.relinked(), durationMs);
        } catch (Throwable e) {
            // Throwable, not only RuntimeException: an Error must still end the job_run row and the ping.
            String reason = Failures.describe(e);
            if (runId != null) {
                try {
                    runs.finish(runId, Status.FAILED, Counters.NONE, reason);
                } catch (RuntimeException suppressed) {
                    e.addSuppressed(suppressed);
                }
            }
            String summary = "Job run %s %s (%s) FAILED: durationMs=%d error=%s"
                    .formatted(runId == null ? "-" : runId, jobName, trigger, elapsedMs(start), reason);
            Instant retryAt = trigger == Trigger.SCHEDULED && Failures.isTransient(e)
                    ? deferRetry(requested, runId) : null;
            if (retryAt == null) {
                log.info(summary);
                pings.fail(summary);
            } else {
                summary = summary.replace(" FAILED: ", " FAILED_RETRYING: ") + " retry_at="
                        + DeferredRetries.format(retryAt);
                log.info(summary);
                pings.log(summary);
            }
            throw e;
        }
    }

    void runScheduled(ImportMode mode) {
        retries.supersede(JOB);
        try {
            run(mode, Trigger.SCHEDULED);
        } catch (AlreadyRunningException e) {
            log.warn("Scheduled parcel {} import skipped: another parcel import is running", mode);
        } catch (RuntimeException e) {
            // ParcelleImporter has already logged the failure with its stack trace.
            Instant retryAt = retries.pendingAt(JOB);
            if (retryAt == null) {
                log.error("Scheduled parcel {} import failed: {}", mode, Failures.describe(e));
            } else {
                log.warn("Scheduled parcel {} import failed on a temporary error, deferred retry at {}: {}", mode,
                        DeferredRetries.format(retryAt), Failures.describe(e));
            }
        }
    }

    /** Schedules the one deferred retry of a failed scheduled run; null when it could not be scheduled. */
    private Instant deferRetry(ImportMode requested, Long failedRunId) {
        try {
            List<Long> ids = failedRunId == null ? List.of() : List.of(failedRunId);
            return retries.schedule(JOB, ids, () -> runRetry(requested, failedRunId, ids));
        } catch (RuntimeException e) {
            log.error("Could not schedule the deferred retry of parcel import {}: {}", requested, Failures.describe(e));
            return null;
        }
    }

    /** The deferred retry: a normal run (lock, deadline, its own /start then success or /fail), never retried. */
    private void runRetry(ImportMode requested, Long failedRunId, List<Long> ids) {
        try {
            run(requested, Trigger.RETRY, true, failedRunId);
        } catch (AlreadyRunningException e) {
            log.warn("Deferred retry of parcel {} import skipped: another parcel import is running", requested);
            runs.retryDropped(ids, "deferred retry skipped: another parcel import was running");
            pinger.fail("Deferred retry of parcel " + requested + " import (job_run " + ids
                    + ") skipped: another parcel import was running");
        } catch (RuntimeException e) {
            log.error("Deferred retry of parcel {} import failed: {}", requested, Failures.describe(e));
        }
    }

    private static long elapsedMs(long startNanos) {
        return Duration.ofNanos(System.nanoTime() - startNanos).toMillis();
    }
}
