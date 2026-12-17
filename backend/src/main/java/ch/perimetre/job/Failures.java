package ch.perimetre.job;

import java.io.IOException;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.springframework.web.client.HttpServerErrorException;
import org.springframework.web.client.RestClientResponseException;

/**
 * A short, one-line reason for a failed run, for {@code job_run.error_message} and the healthchecks.io
 * {@code /fail} body. The full exception, stack trace included, stays in the log.
 *
 * <p>Why: Spring's HTTP exceptions carry the whole response body in their message. On 2026-12-17 SITG answered
 * 503 with a maintenance page holding base64-embedded fonts; that text went into the {@code /fail} ping, which
 * healthchecks.io refused (413 Request Entity Too Large), so the check only saw {@code /start} and went DOWN an
 * hour later as if the job had hung.
 */
public final class Failures {

    static final int MAX_LENGTH = 1500;
    private static final Pattern TITLE = Pattern.compile("<title>\\s*([^<]{1,120}?)\\s*</title>",
            Pattern.CASE_INSENSITIVE);

    private Failures() {
    }

    /**
     * True for a failure worth a deferred retry ({@link DeferredRetries}): HTTP 502, 503 or 504, an I/O error
     * (connection refused or reset, connect or read timeout, a body cut off) or the run's {@link RunDeadline},
     * anywhere in the cause chain. Any other HTTP status (4xx, 500: SITG's answer to a bad query), a parsing error
     * (Jackson 3's exceptions are not {@link IOException}s), a refused source ({@code SitgSourceException}) or a
     * data error is not: retrying would fail the same way.
     */
    public static boolean isTransient(Throwable e) {
        for (Throwable t = e; t != null; t = t.getCause()) {
            if (t instanceof RunDeadline.ExceededException) {
                return true;
            }
            if (t instanceof RestClientResponseException r) {
                return r instanceof HttpServerErrorException && switch (r.getStatusCode().value()) {
                    case 502, 503, 504 -> true;
                    default -> false;
                };
            }
            if (t instanceof IOException) {
                return true;
            }
        }
        return false;
    }

    public static String describe(Throwable e) {
        String text;
        if (e instanceof RestClientResponseException r) {
            // Status line only, plus the page's <title> when the body is HTML ("Maintenance"): never the body.
            Matcher title = TITLE.matcher(r.getResponseBodyAsString());
            text = r.getClass().getName().replaceFirst("^.*\\.", "") + ": HTTP " + r.getStatusCode().value() + " "
                    + r.getStatusText() + (title.find() ? " (page \"" + title.group(1) + "\")" : "");
        } else {
            String message = e.getMessage();
            text = e.getClass().getName() + (message == null ? "" : ": " + message);
        }
        String oneLine = text.replaceAll("\\s+", " ").strip();
        return oneLine.length() <= MAX_LENGTH ? oneLine : oneLine.substring(0, MAX_LENGTH - 1) + "…";
    }
}
