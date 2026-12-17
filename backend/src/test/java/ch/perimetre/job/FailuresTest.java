package ch.perimetre.job;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.net.ConnectException;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;

import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.HttpServerErrorException;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClientException;

class FailuresTest {

    @Test
    void anHttpErrorIsItsStatusLineAndPageTitleNeverItsBody() {
        String page = "<!DOCTYPE html><html><head><title> Maintenance </title><style>src:url(\"data:font;base64,"
                + "QUJD".repeat(50_000) + "\")</style></head><body>x</body></html>";
        // Spring's DefaultResponseErrorHandler puts the body in the message, as in prod's log.
        var e = HttpServerErrorException.create("503 Service Unavailable: \"" + page + "\"",
                HttpStatus.SERVICE_UNAVAILABLE, "Service Unavailable", new HttpHeaders(),
                page.getBytes(StandardCharsets.UTF_8), StandardCharsets.UTF_8);

        assertThat(e.toString()).hasSizeGreaterThan(100_000); // what went into the /fail ping on 2026-12-17
        assertThat(Failures.describe(e)).isEqualTo(
                "HttpServerErrorException$ServiceUnavailable: HTTP 503 Service Unavailable (page \"Maintenance\")");
    }

    @Test
    void anHttpErrorWithoutHtmlIsItsStatusLine() {
        var e = HttpServerErrorException.create(HttpStatus.BAD_GATEWAY, "Bad Gateway", new HttpHeaders(),
                "{\"error\":1}".getBytes(StandardCharsets.UTF_8), StandardCharsets.UTF_8);

        assertThat(Failures.describe(e)).isEqualTo("HttpServerErrorException$BadGateway: HTTP 502 Bad Gateway");
    }

    @Test
    void otherFailuresAreTheirClassAndMessageOnOneLineCapped() {
        assertThat(Failures.describe(new IllegalStateException("SITG\n  down"))).isEqualTo(
                "java.lang.IllegalStateException: SITG down");
        assertThat(Failures.describe(new OutOfMemoryError())).isEqualTo("java.lang.OutOfMemoryError");
        assertThat(Failures.describe(new IllegalStateException("x".repeat(5_000))))
                .hasSize(Failures.MAX_LENGTH).endsWith("…");
    }

    @Test
    void temporaryFailuresAreGatewayAndUnavailableStatusesTimeoutsAndConnectionErrors() {
        assertThat(Failures.isTransient(server(HttpStatus.SERVICE_UNAVAILABLE))).isTrue();
        assertThat(Failures.isTransient(server(HttpStatus.BAD_GATEWAY))).isTrue();
        assertThat(Failures.isTransient(server(HttpStatus.GATEWAY_TIMEOUT))).isTrue();
        assertThat(Failures.isTransient(new ResourceAccessException("I/O error", new ConnectException("refused"))))
                .isTrue();
        assertThat(Failures.isTransient(new ResourceAccessException("I/O error", new HttpTimeoutException("timed out"))))
                .isTrue();
        // A body cut off mid-read, as SitgClient sees it.
        assertThat(Failures.isTransient(new RestClientException("Error while extracting response",
                new IOException("closed")))).isTrue();
        assertThat(Failures.isTransient(new IllegalStateException("wrapped", server(HttpStatus.SERVICE_UNAVAILABLE))))
                .isTrue();
        try (RunDeadline deadline = RunDeadline.start(java.time.Duration.ZERO)) {
            org.assertj.core.api.Assertions.assertThatThrownBy(() -> RunDeadline.check("x"))
                    .satisfies(e -> assertThat(Failures.isTransient(e)).isTrue());
        }
    }

    @Test
    void otherFailuresAreNot() {
        assertThat(Failures.isTransient(server(HttpStatus.INTERNAL_SERVER_ERROR))).isFalse(); // SITG: bad query
        assertThat(Failures.isTransient(HttpClientErrorException.create(HttpStatus.NOT_FOUND, "Not Found",
                new HttpHeaders(), new byte[0], StandardCharsets.UTF_8))).isFalse();
        assertThat(Failures.isTransient(HttpClientErrorException.create(HttpStatus.TOO_MANY_REQUESTS, "Too Many",
                new HttpHeaders(), new byte[0], StandardCharsets.UTF_8))).isFalse();
        // A 404 under an I/O-looking wrapper is still a 404.
        assertThat(Failures.isTransient(new IllegalStateException("layer gone", HttpClientErrorException.create(
                HttpStatus.NOT_FOUND, "Not Found", new HttpHeaders(), new byte[0], StandardCharsets.UTF_8)))).isFalse();
        assertThat(Failures.isTransient(new IllegalStateException("ArcGIS error 400 Invalid query"))).isFalse();
        assertThat(Failures.isTransient(new RestClientException("Error while extracting response",
                new tools.jackson.core.exc.StreamReadException(null, "Unexpected character")))).isFalse();
        assertThat(Failures.isTransient(new org.springframework.dao.DataIntegrityViolationException("dup"))).isFalse();
    }

    private static HttpServerErrorException server(HttpStatus status) {
        return HttpServerErrorException.create(status, status.getReasonPhrase(), new HttpHeaders(), new byte[0],
                StandardCharsets.UTF_8);
    }
}
