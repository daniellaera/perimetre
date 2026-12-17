package ch.perimetre.job;

import java.time.Duration;
import java.time.Instant;

/**
 * An overall deadline for one job run, held by the thread running it (imports are synchronous, one thread per
 * run). Every SITG request goes through {@code ArcgisRetry}, which calls {@link #check} before each attempt, so a
 * run that keeps waiting on SITG (slow pages, retries) fails with {@link ExceededException} instead of holding the
 * scheduler thread: at worst {@link #DEFAULT} plus one request's read timeout. Outside a run (no deadline
 * started) {@link #check} does nothing.
 *
 * <pre>{@code try (RunDeadline deadline = RunDeadline.start(RunDeadline.DEFAULT)) { ... } }</pre>
 */
public final class RunDeadline implements AutoCloseable {

    /**
     * Normal runs take seconds (dossiers ~10 s, a full parcel import ~30 s, a full building import ~5 min); 20
     * minutes leaves room for slow SITG days and still ends well inside the healthchecks.io grace period (1 h).
     */
    public static final Duration DEFAULT = Duration.ofMinutes(20);

    private static final ThreadLocal<RunDeadline> CURRENT = new ThreadLocal<>();

    private final Duration budget;
    private final Instant at;
    private final RunDeadline previous;

    private RunDeadline(Duration budget) {
        this.budget = budget;
        this.at = Instant.now().plus(budget);
        this.previous = CURRENT.get();
    }

    public static RunDeadline start(Duration budget) {
        RunDeadline deadline = new RunDeadline(budget);
        CURRENT.set(deadline);
        return deadline;
    }

    /** @throws ExceededException when this thread's run has passed its deadline */
    public static void check(String what) {
        RunDeadline deadline = CURRENT.get();
        if (deadline != null && !Instant.now().isBefore(deadline.at)) {
            throw new ExceededException(
                    "run deadline of " + deadline.budget.toSeconds() + " s exceeded before " + what);
        }
    }

    @Override
    public void close() {
        if (previous == null) {
            CURRENT.remove();
        } else {
            CURRENT.set(previous);
        }
    }

    public static class ExceededException extends RuntimeException {
        ExceededException(String message) {
            super(message);
        }
    }
}
