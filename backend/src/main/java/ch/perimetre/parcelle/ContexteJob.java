package ch.perimetre.parcelle;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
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
 * The open layers around the parcels (buildings, addresses, zones, local names), scheduled after the parcel
 * import of the same morning: a daily incremental (the buildings, the only layer with a date) and a weekly
 * full (all four). One {@code job_run} row per layer and run, named {@code batiment|adresse|zone|lieu-dit}
 * + {@code -incremental|-full} ({@code fetched}, {@code changed} = rows inserted, modified or removed,
 * {@code max_date_maj_sitg} = newest DATEDT; the notification counters are 0). One optional healthchecks.io
 * check for the whole sequence, env CONTEXTE_HEALTHCHECK_PING_URL (unset = no-op): it fails when any layer fails.
 * No staleness alarm: these layers are not stamped daily. Each layer's run has its own {@link RunDeadline}; the
 * scheduled sequence always ends with a success or {@code /fail} ping ({@link RunPings}), a skipped one included, or
 * with {@code /log} when every failed layer failed on a temporary error: those layers then get one deferred retry
 * ({@link DeferredRetries}), as one sequence with its own {@code /start} and end ping.
 */
@Component
class ContexteJob {

    private static final Logger log = LoggerFactory.getLogger(ContexteJob.class);
    private static final String ZONE = "Europe/Zurich";
    /** This job's key for {@link DeferredRetries}. */
    static final String JOB = "contexte";
    // Run order: buildings first (the only incremental one), then the layers that only need the parcels.
    private static final List<String> ORDER = List.of("batiment", "adresse", "zone", "lieu-dit");

    private final List<LayerImporter> importers;
    private final JobRunRepository runs;
    private final HealthcheckPinger pinger;
    private final DeferredRetries retries;
    private final ReentrantLock lock = new ReentrantLock();

    @Autowired
    ContexteJob(List<LayerImporter> importers, JobRunRepository runs,
            @Value("${CONTEXTE_HEALTHCHECK_PING_URL:}") String pingUrl, DeferredRetries retries) {
        this(importers, runs, HealthcheckPinger.forUrl(pingUrl, "CONTEXTE_HEALTHCHECK_PING_URL"), retries);
    }

    /** For tests: any pinger. */
    ContexteJob(List<LayerImporter> importers, JobRunRepository runs, HealthcheckPinger pinger,
            DeferredRetries retries) {
        this.importers = importers.stream()
                .sorted(java.util.Comparator.comparingInt(i -> ORDER.indexOf(i.jobName()))).toList();
        this.runs = runs;
        this.pinger = pinger;
        this.retries = retries;
    }

    /** A layer whose run failed (RuntimeException), with its job_run id (null when the row could not be written). */
    record LayerFailure(LayerImporter importer, Long runId, RuntimeException error) {
    }

    private record Sequence(List<RunResult> results, List<LayerFailure> failures) {
    }

    record RunResult(String source, long jobRunId, ImportMode mode, long fetched, long changed, long removed,
            long durationMs) {
    }

    @ResponseStatus(HttpStatus.CONFLICT)
    static class AlreadyRunningException extends RuntimeException {
        AlreadyRunningException() {
            super("a parcel-context import is already running");
        }
    }

    // Crons in application.yml (env CONTEXTE_INCREMENTAL_CRON / CONTEXTE_FULL_CRON); the zone is fixed here
    // (ScheduledZoneTest).
    @Scheduled(cron = "${perimetre.contexte.incremental-cron}", zone = ZONE)
    void scheduledIncremental() {
        runScheduled(ImportMode.INCREMENTAL);
    }

    @Scheduled(cron = "${perimetre.contexte.full-cron}", zone = ZONE)
    void scheduledFull() {
        runScheduled(ImportMode.FULL);
    }

    /** The layer named by {@code key} (batiments, adresses, zones, lieux-dits), or all of them when null/"all". */
    List<LayerImporter> select(String key) {
        if (key == null || key.isBlank() || key.equalsIgnoreCase("all")) {
            return importers;
        }
        List<LayerImporter> found = importers.stream().filter(i -> keyOf(i).equalsIgnoreCase(key)).toList();
        if (found.isEmpty()) {
            throw new IllegalArgumentException("unknown source '" + key + "' (batiments, adresses, zones, "
                    + "lieux-dits or all)");
        }
        return found;
    }

    static String keyOf(LayerImporter i) {
        return switch (i.jobName()) {
            case "lieu-dit" -> "lieux-dits";
            default -> i.jobName() + "s";
        };
    }

    /** A run without pings (manual): stops at the first failing layer and throws its error. */
    List<RunResult> run(List<LayerImporter> selected, ImportMode mode, Trigger trigger) {
        Sequence seq = runSequence(selected, mode, trigger, Map.of(), true);
        if (!seq.failures().isEmpty()) {
            throw seq.failures().get(0).error();
        }
        return seq.results();
    }

    /**
     * A run reported to CONTEXTE_HEALTHCHECK_PING_URL (scheduled, deferred retry, or manual with {@code ping=true}):
     * every layer runs, then one end signal. Throws the first layer's error when any failed.
     */
    List<RunResult> runPinged(List<LayerImporter> selected, ImportMode mode, Trigger trigger,
            Map<LayerImporter, Long> retryOf) {
        try (RunPings pings = RunPings.start(pinger, true)) {
            Sequence seq;
            try {
                seq = runSequence(selected, mode, trigger, retryOf, false);
            } catch (AlreadyRunningException e) {
                pings.fail("parcel-context " + mode + " (" + trigger + ") skipped: another parcel-context import is"
                        + " still running");
                throw e;
            }
            if (seq.failures().isEmpty()) {
                pings.success("parcel-context %s (%s) SUCCESS: %s".formatted(mode, trigger, seq.results().stream()
                        .map(r -> r.source() + " fetched=" + r.fetched() + " changed=" + r.changed()).toList()));
                return seq.results();
            }
            String summary = "parcel-context %s (%s) FAILED: %s".formatted(mode, trigger, String.join("; ",
                    seq.failures().stream().map(f -> f.importer().jobName() + " job_run " + f.runId() + " error="
                            + Failures.describe(f.error())).toList()));
            boolean temporary = trigger == Trigger.SCHEDULED
                    && seq.failures().stream().allMatch(f -> Failures.isTransient(f.error()));
            Instant retryAt = temporary ? deferRetry(mode, seq.failures()) : null;
            if (retryAt == null) {
                log.info(summary);
                pings.fail(summary);
            } else {
                summary = summary.replace(" FAILED: ", " FAILED_RETRYING: ") + " retry_at="
                        + DeferredRetries.format(retryAt);
                log.info(summary);
                pings.log(summary);
            }
            throw seq.failures().get(0).error();
        }
    }

    private Sequence runSequence(List<LayerImporter> selected, ImportMode mode, Trigger trigger,
            Map<LayerImporter, Long> retryOf, boolean stopAtFirstFailure) {
        if (!lock.tryLock()) {
            throw new AlreadyRunningException();
        }
        try {
            List<RunResult> results = new ArrayList<>();
            List<LayerFailure> failures = new ArrayList<>();
            for (LayerImporter importer : selected) {
                RunResult r = runOne(importer, mode, trigger, retryOf.get(importer), failures);
                if (r != null) {
                    results.add(r);
                } else if (stopAtFirstFailure) {
                    break;
                }
            }
            return new Sequence(results, failures);
        } finally {
            lock.unlock();
        }
    }

    /** One layer, with its own deadline; null when it failed (recorded in {@code failures}). An Error propagates. */
    private RunResult runOne(LayerImporter importer, ImportMode requested, Trigger trigger, Long retryOf,
            List<LayerFailure> failures) {
        try (RunDeadline deadline = RunDeadline.start(RunDeadline.DEFAULT)) {
            return runOneReporting(importer, requested, trigger, retryOf, failures);
        }
    }

    private RunResult runOneReporting(LayerImporter importer, ImportMode requested, Trigger trigger, Long retryOf,
            List<LayerFailure> failures) {
        long start = System.nanoTime();
        Long runId = null;
        String jobName = importer.jobName() + "-" + requested.name().toLowerCase(Locale.ROOT);
        try {
            ImportMode mode = importer.effectiveMode(requested);
            jobName = importer.jobName() + "-" + mode.name().toLowerCase(Locale.ROOT);
            runId = runs.start(jobName, trigger, retryOf);
            LayerImporter.Result r = importer.run(mode);
            runs.finish(runId, Status.SUCCESS, new Counters(Math.toIntExact(r.fetched()),
                    Math.toIntExact(r.changed()), 0, 0, 0, r.maxDate()), null);
            log.info("Job run {} {} ({}) SUCCESS: fetched={} changed={} removed={} max_date_mut={} durationMs={}",
                    runId, jobName, trigger, r.fetched(), r.changed(), r.removed(), r.maxDate(), elapsed(start));
            return new RunResult(importer.source(), runId, r.mode(), r.fetched(), r.changed(), r.removed(),
                    elapsed(start));
        } catch (Throwable e) {
            // Throwable, not only RuntimeException: an Error must still end the job_run row.
            String reason = Failures.describe(e);
            if (runId != null) {
                try {
                    runs.finish(runId, Status.FAILED, Counters.NONE, reason);
                } catch (RuntimeException suppressed) {
                    e.addSuppressed(suppressed);
                }
            }
            log.info("Job run {} {} ({}) FAILED: durationMs={} error={}", runId == null ? "-" : runId, jobName,
                    trigger, elapsed(start), reason);
            if (e instanceof RuntimeException re) {
                failures.add(new LayerFailure(importer, runId, re));
                return null;
            }
            throw e;
        }
    }

    void runScheduled(ImportMode mode) {
        retries.supersede(JOB);
        List<LayerImporter> selected = mode == ImportMode.FULL ? importers
                : importers.stream().filter(LayerImporter::supportsIncremental).toList();
        try {
            runPinged(selected, mode, Trigger.SCHEDULED, Map.of());
        } catch (AlreadyRunningException e) {
            log.warn("Scheduled parcel-context {} import skipped: another one is running", mode);
        } catch (RuntimeException e) {
            Instant retryAt = retries.pendingAt(JOB);
            if (retryAt == null) {
                log.error("Scheduled parcel-context {} import failed: {}", mode, Failures.describe(e));
            } else {
                log.warn("Scheduled parcel-context {} import failed on a temporary error, deferred retry at {}: {}",
                        mode, DeferredRetries.format(retryAt), Failures.describe(e));
            }
        }
    }

    /** Schedules the one deferred retry of the failed layers; null when it could not be scheduled. */
    private Instant deferRetry(ImportMode mode, List<LayerFailure> failures) {
        try {
            Map<LayerImporter, Long> retryOf = new LinkedHashMap<>();
            failures.forEach(f -> retryOf.put(f.importer(), f.runId()));
            List<Long> ids = failures.stream().map(LayerFailure::runId).filter(java.util.Objects::nonNull).toList();
            return retries.schedule(JOB, ids, () -> runRetry(mode, retryOf, ids));
        } catch (RuntimeException e) {
            log.error("Could not schedule the deferred retry of parcel-context {}: {}", mode, Failures.describe(e));
            return null;
        }
    }

    /** The deferred retry of the failed layers: one pinged sequence (its own /start, then success or /fail). */
    private void runRetry(ImportMode mode, Map<LayerImporter, Long> retryOf, List<Long> ids) {
        try {
            runPinged(List.copyOf(retryOf.keySet()), mode, Trigger.RETRY, retryOf);
        } catch (AlreadyRunningException e) {
            log.warn("Deferred retry of parcel-context {} skipped: another one is running", mode);
            runs.retryDropped(ids, "deferred retry skipped: another parcel-context import was running");
        } catch (RuntimeException e) {
            log.error("Deferred retry of parcel-context {} failed: {}", mode, Failures.describe(e));
        }
    }

    private static long elapsed(long startNanos) {
        return Duration.ofNanos(System.nanoTime() - startNanos).toMillis();
    }
}
