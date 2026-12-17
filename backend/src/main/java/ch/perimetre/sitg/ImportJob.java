package ch.perimetre.sitg;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.time.ZoneOffset;
import java.util.Locale;
import java.util.concurrent.locks.ReentrantLock;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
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
import ch.perimetre.notification.NotificationDispatcher;
import ch.perimetre.notification.NotificationDispatcher.DispatchResult;

/**
 * Import followed by notification dispatch; scheduled, and serialised by an in-process lock. Every run
 * writes one {@code job_run} row and one INFO summary line; scheduled runs (and manual ones asked to) also ping
 * HEALTHCHECK_PING_URL. A run whose newest fetched {@code date_maj_2} is older than {@link #MAX_SOURCE_AGE} ends
 * STALE_SOURCE (pinged as a failure): SITG normally publishes every day. A run whose dispatch threw, or where a
 * push failed for another reason than an invalid token, ends DISPATCH_FAILED (pinged as a failure too).
 * Every run has a {@link RunDeadline} and, when it pings, always ends with a success or {@code /fail} ping
 * ({@link RunPings}), whatever ended it; failures are reported by a short reason ({@link Failures}). A scheduled
 * run that fails on a temporary error gets one deferred retry ({@link DeferredRetries}): {@code /log}, not
 * {@code /fail}, and FAILED_RETRYING.
 */
@Component
class ImportJob {

    private static final Logger log = LoggerFactory.getLogger(ImportJob.class);
    private static final String ZONE = "Europe/Zurich";
    /** This job's key for {@link DeferredRetries}: incremental and full runs share the lock and the check. */
    static final String JOB = "import";
    // 4, not 3: SITG's stamps have 3-day gaps a few times a year (e.g. 2026-10-10 → 13), which the 3-day
    // cursor still covers; on 2025-01..2026-10 only the 5-day outage of 2025-05-16 would have alerted.
    static final Duration MAX_SOURCE_AGE = Duration.ofDays(4);

    private final SitgImporter importer;
    private final NotificationDispatcher dispatcher;
    private final JobRunRepository runs;
    private final HealthcheckPinger pinger;
    private final DeferredRetries retries;
    private final ReentrantLock lock = new ReentrantLock();

    ImportJob(SitgImporter importer, NotificationDispatcher dispatcher, JobRunRepository runs,
            HealthcheckPinger pinger, DeferredRetries retries) {
        this.importer = importer;
        this.dispatcher = dispatcher;
        this.runs = runs;
        this.pinger = pinger;
        this.retries = retries;
    }

    record RunResult(long jobRunId, ImportMode mode, long fetched, long inserted, long updated, int events,
            int notifications, int pushes, int fcmErrors, long durationMs) {
    }

    @ResponseStatus(HttpStatus.CONFLICT)
    static class ImportAlreadyRunningException extends RuntimeException {
        ImportAlreadyRunningException() {
            super("an import is already running");
        }
    }

    // Both crons are set in application.yml (env IMPORT_INCREMENTAL_CRON / IMPORT_FULL_CRON), after SITG's
    // morning publication. The zone stays fixed here: ScheduledZoneTest checks it.
    @Scheduled(cron = "${perimetre.import.incremental-cron}", zone = ZONE)
    void scheduledIncremental() {
        runScheduled(ImportMode.INCREMENTAL);
    }

    @Scheduled(cron = "${perimetre.import.full-cron}", zone = ZONE)
    void scheduledFull() {
        runScheduled(ImportMode.FULL);
    }

    /** {@link #run(ImportMode, Trigger, boolean)}, pinging the healthcheck for scheduled runs only. */
    RunResult run(ImportMode mode, Trigger trigger) {
        return run(mode, trigger, trigger == Trigger.SCHEDULED);
    }

    /**
     * Runs the import, then dispatches the events it created. A dispatch failure is logged but does not fail
     * the run: the import is committed and its notifications stay PENDING (the job_run row says
     * DISPATCH_FAILED). With {@code ping}, the run reports to HEALTHCHECK_PING_URL like a scheduled one (a manual
     * run after a fix turns the check green again).
     *
     * @throws ImportAlreadyRunningException when another run holds the lock
     */
    RunResult run(ImportMode mode, Trigger trigger, boolean ping) {
        return run(mode, trigger, ping, null);
    }

    private RunResult run(ImportMode mode, Trigger trigger, boolean ping, Long retryOf) {
        if (!lock.tryLock()) {
            throw new ImportAlreadyRunningException();
        }
        try {
            return runLocked(mode, trigger, ping, retryOf);
        } finally {
            lock.unlock();
        }
    }

    private RunResult runLocked(ImportMode mode, Trigger trigger, boolean ping, Long retryOf) {
        try (RunPings pings = RunPings.start(pinger, ping);
                RunDeadline deadline = RunDeadline.start(RunDeadline.DEFAULT)) {
            return runReporting(mode, trigger, pings, retryOf);
        }
    }

    private RunResult runReporting(ImportMode mode, Trigger trigger, RunPings pings, Long retryOf) {
        String jobName = "import-" + mode.name().toLowerCase(Locale.ROOT);
        long start = System.nanoTime();
        Instant startedAt = Instant.now();
        Long runId = null;
        try {
            runId = runs.start(jobName, trigger, retryOf);
            SitgImporter.ImportResult imported = importer.run(mode);
            DispatchResult dispatched;
            String dispatchError = null;
            try {
                dispatched = dispatcher.dispatch(imported.eventIds());
            } catch (RuntimeException e) {
                log.error("Notification dispatch failed for {} events", imported.eventIds().size(), e);
                dispatched = DispatchResult.NONE;
                dispatchError = "dispatch failed: " + Failures.describe(e);
            }
            if (dispatchError == null && dispatched.sendFailures() > 0) {
                dispatchError = dispatched.sendFailures() + " push(es) failed for another reason than an invalid"
                        + " token (FCM?): their notifications are FAILED, see the backend log";
            }
            String staleError = !isStale(imported.maxDateMaj(), startedAt) ? null
                    : imported.maxDateMaj() == null
                            ? "stale source: the run fetched no dossier (none stamped in the window, or none readable)"
                            : "stale source: newest date_maj_2 " + imported.maxDateMaj() + " is older than "
                                    + MAX_SOURCE_AGE.toDays() + " days";
            Status status = dispatchError != null ? Status.DISPATCH_FAILED
                    : staleError != null ? Status.STALE_SOURCE : Status.SUCCESS;
            String error = dispatchError != null ? dispatchError : staleError;
            Counters counters = new Counters(Math.toIntExact(imported.fetched()), imported.eventIds().size(),
                    dispatched.notifications(), dispatched.pushes(), dispatched.pushErrors(), imported.maxDateMaj());
            runs.finish(runId, status, counters, error);
            long durationMs = elapsedMs(start);
            String summary = summary(runId, jobName, trigger, status, counters, durationMs);
            if (status == Status.STALE_SOURCE) {
                log.warn("{} ({})", summary, staleError);
            } else {
                log.info(summary);
            }
            if (status == Status.SUCCESS) {
                pings.success(summary);
            } else {
                pings.fail(summary + "\n" + error);
            }
            return new RunResult(runId, mode, imported.fetched(), imported.inserted(), imported.updated(),
                    imported.eventIds().size(), dispatched.notifications(), dispatched.pushes(),
                    dispatched.pushErrors(), durationMs);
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
            String summary = summary(runId, jobName, trigger, Status.FAILED, Counters.NONE, elapsedMs(start))
                    + " error=" + reason;
            Instant retryAt = trigger == Trigger.SCHEDULED && Failures.isTransient(e) ? deferRetry(mode, runId) : null;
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

    private void runScheduled(ImportMode mode) {
        retries.supersede(JOB);
        try {
            run(mode, Trigger.SCHEDULED);
        } catch (ImportAlreadyRunningException e) {
            log.warn("Scheduled {} import skipped: another import is running", mode);
        } catch (RuntimeException e) {
            // SitgImporter has already logged the failure with its stack trace.
            Instant retryAt = retries.pendingAt(JOB);
            if (retryAt == null) {
                log.error("Scheduled {} import failed: {}", mode, Failures.describe(e));
            } else {
                log.warn("Scheduled {} import failed on a temporary error, deferred retry at {}: {}", mode,
                        DeferredRetries.format(retryAt), Failures.describe(e));
            }
        }
    }

    /** Schedules the one deferred retry of a failed scheduled run; null when it could not be scheduled. */
    private Instant deferRetry(ImportMode mode, Long failedRunId) {
        try {
            List<Long> ids = failedRunId == null ? List.of() : List.of(failedRunId);
            return retries.schedule(JOB, ids, () -> runRetry(mode, failedRunId, ids));
        } catch (RuntimeException e) {
            log.error("Could not schedule the deferred retry of import {}: {}", mode, Failures.describe(e));
            return null;
        }
    }

    /** The deferred retry: a normal run (lock, deadline, its own /start then success or /fail), never retried. */
    private void runRetry(ImportMode mode, Long failedRunId, List<Long> ids) {
        try {
            run(mode, Trigger.RETRY, true, failedRunId);
        } catch (ImportAlreadyRunningException e) {
            log.warn("Deferred retry of {} import skipped: another import is running", mode);
            runs.retryDropped(ids, "deferred retry skipped: another import was running");
            pinger.fail("Deferred retry of " + mode + " import (job_run " + ids
                    + ") skipped: another import was running");
        } catch (RuntimeException e) {
            log.error("Deferred retry of {} import failed: {}", mode, Failures.describe(e));
        }
    }

    /**
     * True when the newest {@code date_maj_2} a run fetched (midnight UTC) is more than {@link #MAX_SOURCE_AGE}
     * before {@code runStart}, or when it fetched nothing (nothing in the incremental's 3-day window).
     */
    static boolean isStale(LocalDate maxDateMaj, Instant runStart) {
        return maxDateMaj == null
                || maxDateMaj.atStartOfDay(ZoneOffset.UTC).toInstant().isBefore(runStart.minus(MAX_SOURCE_AGE));
    }

    private static String summary(Long runId, String jobName, Trigger trigger, Status status, Counters c,
            long durationMs) {
        return ("Job run %s %s (%s) %s: fetched=%s changed=%s notified=%s pushes=%s fcm_errors=%s max_date_maj=%s"
                + " durationMs=%d")
                .formatted(runId == null ? "-" : runId, jobName, trigger, status, c.fetched(), c.changed(),
                        c.notified(), c.pushes(), c.fcmErrors(), c.maxDateMajSitg(), durationMs);
    }

    private static long elapsedMs(long startNanos) {
        return Duration.ofNanos(System.nanoTime() - startNanos).toMillis();
    }
}
