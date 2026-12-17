package ch.perimetre.job;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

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
