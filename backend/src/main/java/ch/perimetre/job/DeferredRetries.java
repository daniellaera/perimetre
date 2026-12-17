package ch.perimetre.job;

import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ScheduledFuture;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.TaskScheduler;
import org.springframework.stereotype.Component;

/**
 * The deferred retry of a scheduled run that failed on a temporary error ({@link Failures#isTransient}: SITG
 * 502/503/504, a timeout, a connection error, the run deadline), once its in-run attempts are used up. SITG's
 * maintenance windows last longer than those attempts (2026-12-17: still 503 after 25 minutes).
 *
 * <ul>
 * <li>The failed run ends FAILED_RETRYING with a {@code /log} ping (no {@code /fail}), and ONE retry is scheduled
 * {@link #delay} later (45 min: inside the healthchecks.io grace of 1 h).</li>
 * <li>The retry is a normal run (trigger RETRY, {@code retry_of} = the failed run): the job's lock, its own
 * {@code /start}, the 20-minute deadline, then success or {@code /fail}. A retry never schedules another.</li>
 * <li>At most one pending retry per job (dossiers, parcels, context). A scheduled run of the same job that starts
 * first supersedes it ({@link #supersede}).</li>
 * <li>In memory only: a restart drops it, {@link JobRunRepository#markLostRetries} says so at startup, and the
 * next scheduled run catches up through the 3-day overlap.</li>
 * </ul>
 */
@Component
public class DeferredRetries {

    private static final Logger log = LoggerFactory.getLogger(DeferredRetries.class);
    private static final ZoneId ZURICH = ZoneId.of("Europe/Zurich");

    private final TaskScheduler scheduler;
    private final JobRunRepository runs;
    private final Duration delay;
    private final Map<String, Pending> pending = new ConcurrentHashMap<>();

    private static final class Pending {
        final Instant at;
        final List<Long> failedRunIds;
        volatile ScheduledFuture<?> future;

        Pending(Instant at, List<Long> failedRunIds) {
            this.at = at;
            this.failedRunIds = failedRunIds;
        }

        void cancel() {
            ScheduledFuture<?> f = future;
            if (f != null) {
                f.cancel(false);
            }
        }
    }

    public DeferredRetries(TaskScheduler scheduler, JobRunRepository runs,
            @Value("${perimetre.jobs.retry-delay}") Duration delay) {
        this.scheduler = scheduler;
        this.runs = runs;
        this.delay = delay;
    }

    /**
     * Schedules the one retry of {@code job} for the given failed runs (marked FAILED_RETRYING) and returns when
     * it will run. Any retry still pending for that job is replaced (it cannot happen in practice: a pending retry
     * is superseded by the job's next scheduled run, and a retry never schedules another).
     */
    public Instant schedule(String job, List<Long> failedRunIds, Runnable retry) {
        runs.markRetrying(failedRunIds);
        Instant at = Instant.now().plus(delay);
        Pending p = new Pending(at, List.copyOf(failedRunIds));
        Pending previous = pending.put(job, p); // before scheduling: the task only runs while it is still pending
        if (previous != null) {
            previous.cancel();
        }
        p.future = scheduler.schedule(() -> {
            if (pending.remove(job, p)) {
                log.info("Deferred retry of {} (job_run {}) starting", job, failedRunIds);
                retry.run();
            }
        }, at);
        log.warn("{} failed on a temporary error: one deferred retry at {} (job_run {})", job, format(at),
                failedRunIds);
        return at;
    }

    /** Called by every scheduled run of {@code job} as it starts: a retry still pending is no longer needed. */
    public void supersede(String job) {
        Pending p = pending.remove(job);
        if (p != null) {
            p.cancel();
            runs.retryDropped(p.failedRunIds, "deferred retry superseded by the next scheduled run");
            log.info("Deferred retry of {} planned for {} cancelled: the scheduled run came first", job, format(p.at));
        }
    }

    /** When the pending retry of {@code job} runs, or null. */
    public Instant pendingAt(String job) {
        Pending p = pending.get(job);
        return p == null ? null : p.at;
    }

    public static String format(Instant at) {
        return at.atZone(ZURICH).truncatedTo(ChronoUnit.SECONDS).toLocalTime() + " Europe/Zurich";
    }
}
