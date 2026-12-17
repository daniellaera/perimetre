package ch.perimetre.job;

/**
 * The healthchecks.io pings of one run: {@code /start} when opened, then exactly one end signal (success,
 * {@code /fail}, or {@code /log} when a deferred retry takes over). {@link #close}
 * (try-with-resources) sends {@code /fail} when the run sent none, whatever ended it (an {@link Error}, a bug in
 * the job itself), so a run never leaves a {@code /start} without an end. Disabled (manual runs) = no pings.
 */
public final class RunPings implements AutoCloseable {

    private final HealthcheckPinger pinger;
    private final boolean enabled;
    private boolean ended;

    private RunPings(HealthcheckPinger pinger, boolean enabled) {
        this.pinger = pinger;
        this.enabled = enabled;
    }

    public static RunPings start(HealthcheckPinger pinger, boolean enabled) {
        RunPings pings = new RunPings(pinger, enabled);
        if (enabled) {
            pinger.start();
        }
        return pings;
    }

    public void success(String body) {
        if (enabled && !ended) {
            ended = true;
            pinger.success(body);
        }
    }

    public void fail(String body) {
        if (enabled && !ended) {
            ended = true;
            pinger.fail(body);
        }
    }

    /**
     * Ends the run with a {@code /log} ping, neither success nor failure: the run failed on a temporary error and a
     * deferred retry will send its own {@code /start} and end signal ({@link DeferredRetries}).
     */
    public void log(String body) {
        if (enabled && !ended) {
            ended = true;
            pinger.log(body);
        }
    }

    @Override
    public void close() {
        fail("the run ended without reporting a result (see the backend log)");
    }
}
