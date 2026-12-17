package ch.perimetre.job;

import java.time.Duration;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

/**
 * Dead-man's switch for the scheduled imports, healthchecks.io style: {@code <url>/start} when a run
 * starts, {@code <url>} on success, {@code <url>/fail} on failure, each with a short text body. The URL
 * comes from the env var HEALTHCHECK_PING_URL; unset or blank means every ping is a no-op. A ping that
 * fails is retried once after {@link #RETRY_DELAY}, then logged (without the URL, whose path is the secret);
 * it never fails the run. Bodies are cut to {@link #MAX_BODY_CHARS}: healthchecks.io refuses large bodies (413),
 * and a refused {@code /fail} leaves the check waiting on its {@code /start} (2026-12-17).
 */
@Component
public class HealthcheckPinger {

    private static final Logger log = LoggerFactory.getLogger(HealthcheckPinger.class);
    private static final Duration TIMEOUT = Duration.ofSeconds(10);
    static final Duration RETRY_DELAY = Duration.ofSeconds(2);
    // healthchecks.io keeps 100 kB of a body at most; 10,000 chars stay below that even in 4-byte UTF-8.
    static final int MAX_BODY_CHARS = 10_000;

    private final String url;
    private final String envName;
    private final RestClient client;

    @Autowired
    HealthcheckPinger(@Value("${HEALTHCHECK_PING_URL:}") String url) {
        this(url, RestClient.builder().requestFactory(timeouts()));
    }

    /** A pinger for another check (e.g. the parcel import's), named by the env var its URL comes from. */
    public static HealthcheckPinger forUrl(String url, String envName) {
        return new HealthcheckPinger(url, RestClient.builder().requestFactory(timeouts()), envName);
    }

    HealthcheckPinger(String url, RestClient.Builder builder) {
        this(url, builder, "HEALTHCHECK_PING_URL");
    }

    private HealthcheckPinger(String url, RestClient.Builder builder, String envName) {
        this.envName = envName;
        String trimmed = url == null ? "" : url.trim();
        this.url = trimmed.endsWith("/") ? trimmed.substring(0, trimmed.length() - 1) : trimmed;
        this.client = builder.build();
        log.info(this.url.isEmpty() ? "{} not set: no dead-man's-switch pings"
                : "Scheduled imports ping {}", envName);
    }

    public void start() {
        ping("/start", "");
    }

    public void success(String body) {
        ping("", body);
    }

    public void fail(String body) {
        ping("/fail", body);
    }

    /** {@code <url>/log}: an event in the check's log, neither success nor failure (a deferred retry is coming). */
    public void log(String body) {
        ping("/log", body);
    }

    private void ping(String suffix, String body) {
        if (url.isEmpty()) {
            return;
        }
        String capped = body == null || body.length() <= MAX_BODY_CHARS ? body
                : body.substring(0, MAX_BODY_CHARS - 20) + "\n… (truncated)";
        String name = suffix.isEmpty() ? "success" : suffix;
        for (int attempt = 1; attempt <= 2; attempt++) {
            try {
                client.post().uri(url + suffix).body(capped == null ? "" : capped).retrieve().toBodilessEntity();
                if (attempt > 1) {
                    log.info("Healthcheck ping '{}' sent on attempt {}", name, attempt);
                }
                return;
            } catch (RuntimeException e) {
                // Only the status line (a response body may be an HTML page), and never the URL: an I/O error's
                // message names it, and its path is the secret.
                log.warn("Healthcheck ping '{}' failed (attempt {} of 2): {}", name, attempt,
                        Failures.describe(e).replace(url, "<ping url>"));
            }
            if (attempt == 1 && !pause()) {
                return;
            }
        }
    }

    private static boolean pause() {
        try {
            Thread.sleep(RETRY_DELAY);
            return true;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    private static SimpleClientHttpRequestFactory timeouts() {
        SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(TIMEOUT);
        factory.setReadTimeout(TIMEOUT);
        return factory;
    }
}
