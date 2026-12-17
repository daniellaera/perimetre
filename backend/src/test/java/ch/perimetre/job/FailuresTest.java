package ch.perimetre.job;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;

import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.web.client.HttpServerErrorException;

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
}
