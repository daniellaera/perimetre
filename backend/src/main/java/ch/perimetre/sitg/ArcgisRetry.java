package ch.perimetre.sitg;

import java.io.IOException;
import java.net.http.HttpClient;
import java.time.Duration;
import java.util.function.Consumer;
import java.util.function.Supplier;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.web.client.HttpServerErrorException;
import org.springframework.web.client.RestClientException;

import ch.perimetre.job.RunDeadline;

/**
 * Per-request retry policy for SITG's ArcGIS servers, shared by the dossier and parcel imports: up to
 * {@link #MAX_ATTEMPTS} attempts on an I/O error (connection reset, timeout, truncated body) and on HTTP 502, 503
 * or 504 (gateway or service unavailable: transient by definition), one retry on any other 5xx (bad queries get a
 * 500 maintenance page, which retrying further would not fix), backoff 2 s then 4 s. Anything else (4xx, ArcGIS
 * error bodies) is not retried. Before every attempt the run's {@link RunDeadline} is checked: a run past it fails.
 */
public final class ArcgisRetry {

    private static final Logger log = LoggerFactory.getLogger(ArcgisRetry.class);

    public static final int MAX_ATTEMPTS = 3;
    /** Time to open a connection to SITG. */
    public static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(10);
    /**
     * Time for one whole request: Spring 7's JDK request factory applies its read timeout to the response body
     * too (it cancels the exchange and closes the stream), so a page that stalls mid-body also ends here.
     */
    public static final Duration READ_TIMEOUT = Duration.ofSeconds(60);
    private static final Duration FIRST_BACKOFF = Duration.ofSeconds(2);

    private ArcgisRetry() {
    }

    /** The request factory of every SITG client; {@code readTimeout} is shortened by tests. */
    public static JdkClientHttpRequestFactory requestFactory(Duration readTimeout) {
        Duration connect = readTimeout.compareTo(CONNECT_TIMEOUT) < 0 ? readTimeout : CONNECT_TIMEOUT;
        var factory = new JdkClientHttpRequestFactory(HttpClient.newBuilder().connectTimeout(connect).build());
        factory.setReadTimeout(readTimeout);
        return factory;
    }

    public static <T> T call(String what, int offset, Consumer<Duration> sleeper, Supplier<T> request) {
        boolean serverErrorRetried = false;
        for (int attempt = 1; ; attempt++) {
            RunDeadline.check(what + " at offset " + offset + " (attempt " + attempt + ")");
            try {
                return request.get();
            } catch (HttpServerErrorException e) {
                if ((serverErrorRetried && !isTransient(e)) || attempt == MAX_ATTEMPTS) {
                    throw e;
                }
                serverErrorRetried = true;
                log.warn("{} returned {} at offset {} (attempt {}), retrying", what, e.getStatusCode(), offset, attempt);
            } catch (RestClientException e) {
                if (!isIoError(e) || attempt == MAX_ATTEMPTS) {
                    throw e;
                }
                log.warn("{} I/O error at offset {} (attempt {}), retrying: {}", what, offset, attempt, e.toString());
            }
            sleeper.accept(FIRST_BACKOFF.multipliedBy(1L << (attempt - 1)));
        }
    }

    public static void sleep(Duration duration) {
        try {
            Thread.sleep(duration);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("interrupted while waiting to retry SITG", e);
        }
    }

    private static boolean isTransient(HttpServerErrorException e) {
        int status = e.getStatusCode().value();
        return status == 502 || status == 503 || status == 504;
    }

    // ResourceAccessException (no response: reset, connect/read timeout) or a body cut off mid-read.
    private static boolean isIoError(Throwable e) {
        for (Throwable t = e; t != null; t = t.getCause()) {
            if (t instanceof IOException) {
                return true;
            }
        }
        return false;
    }
}
