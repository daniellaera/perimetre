package ch.perimetre.sitg;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.web.client.HttpServerErrorException;
import org.springframework.web.client.ResourceAccessException;

import ch.perimetre.job.Failures;
import ch.perimetre.job.RunDeadline;

/**
 * SitgClient's retries against a raw local HTTP/1.1 server, so the real JDK client sees a real connection
 * reset, read timeout or truncated body (the 2026-10-27 dry run failed on "Connection reset"). The JDK
 * client sometimes retries a GET once by itself when a connection closes before any response byte, so
 * attempts and backoff are counted with read timeouts, which it never retries.
 */
class SitgClientRetryTest {

    private static final String PAGE = """
            {"type":"FeatureCollection","features":[{"type":"Feature",
             "geometry":{"type":"Point","coordinates":[6.15,46.2]},
             "properties":{"id_dossier":"APA 1/1","type_dossier":"APA","statut":"ENREGISTREMENT",
                           "date_depot":1793059200000,"date_maj_2":1793059200000}}]}""";

    // The layer as SITG serves it since 2026-11 (SIT_AUTOR_DOSSIER at the services root): upper-case names.
    private static final String PAGE_UPPER_CASE = """
            {"type":"FeatureCollection","features":[{"type":"Feature","id":178442,
             "geometry":{"type":"Point","coordinates":[6.13,46.21]},
             "properties":{"OBJECTID":178442,"ID_DOSSIER":"DP 341189/1","TYPE_DOSSIER":"DP","TYPE_OPERATION":"--",
                           "NOM_DOSSIER":"Demande préalable","STATUT":"INSTRUCTION","DATE_DEPOT":1759190400000,
                           "DESCRIPTION":"Surélévation de 2 niveaux","OPERATION":"Non renseigné","ORIGINE":"AC-DEM",
                           "DATE_MAJ_2":1796256000000,"LIEN_SAD":"https://app2.ge.ch/sadconsult/dossier/DP/341189/1"}}],
             "properties":{"exceededTransferLimit":false}}""";

    private static final String LAYER_FIELDS = """
            {"name":"OBJECTID","type":"esriFieldTypeOID"},{"name":"ID_DOSSIER","type":"esriFieldTypeString"},
            {"name":"TYPE_DOSSIER","type":"esriFieldTypeString"},{"name":"TYPE_OPERATION","type":"esriFieldTypeString"},
            {"name":"DATE_DEPOT","type":"esriFieldTypeDate"},{"name":"DESCRIPTION","type":"esriFieldTypeString"},
            {"name":"OPERATION","type":"esriFieldTypeString"},{"name":"DATE_MAJ_2","type":"esriFieldTypeDate"},
            {"name":"LIEN_SAD","type":"esriFieldTypeString"}""";

    // SITG's answer for the old Hosted URL since 2026-12-02 (abridged).
    private static final String NOT_FOUND_PAGE = """
            <html lang="en"><head><title>Error: Service Hosted/SIT_AUTOR_DOSSIER/MapServer not found </title></head>
            <body><b>Error: </b>Service Hosted/SIT_AUTOR_DOSSIER/MapServer not found <br/><b>Code: </b>404</body></html>""";

    // SITG's 503 of 2026-12-17 (abridged): a maintenance page with base64-embedded fonts. Its full text in the
    // /fail ping made healthchecks.io answer 413.
    static final String MAINTENANCE_PAGE = "<!DOCTYPE html> <html> <head> <meta charset=\"utf-8\"> <title>Maintenance</title>"
            + " <style> @font-face{font-family:'icomoon';src:url(\"data:application/vnd.ms-fontobject;base64,"
            + "UAUAAKwEAAABAAIA".repeat(8_000) + "\")}</style></head><body>Maintenance en cours</body></html>";

    enum Reply {
        RESET, HANG, STALLED_BODY, TRUNCATED, ERROR_500, ERROR_503, ARCGIS_ERROR, OK, OK_UPPER_CASE, NOT_FOUND, ARCGIS_NOT_FOUND,
        LAYER_OK, LAYER_WITHOUT_STATUT, LAYER_POLYGON
    }

    private final ConcurrentLinkedQueue<Reply> script = new ConcurrentLinkedQueue<>();
    private final AtomicInteger requests = new AtomicInteger();
    private final List<Duration> sleeps = new CopyOnWriteArrayList<>();
    private final List<Socket> open = new CopyOnWriteArrayList<>();
    private ServerSocket server;
    private SitgClient client;

    @BeforeEach
    void start() throws IOException {
        server = new ServerSocket(0);
        Thread.ofVirtual().start(this::acceptLoop);
        client = new SitgClient("http://localhost:" + server.getLocalPort() + "/layer/0", Duration.ofMillis(500),
                sleeps::add);
    }

    @AfterEach
    void stop() throws IOException {
        server.close();
        for (Socket s : open) {
            s.close();
        }
    }

    @Test
    void connectionResetsAreRetried() {
        script(Reply.RESET, Reply.RESET, Reply.OK);

        List<SitgPage.Feature> features = client.fetchModifiedSince(Instant.parse("2026-10-24T02:15:00Z"));

        assertThat(features).singleElement().satisfies(f -> assertThat(f.properties().idDossier()).isEqualTo("APA 1/1"));
        assertThat(sleeps).isNotEmpty();
    }

    @Test
    void timeoutsAreRetriedWithBackoff() {
        script(Reply.HANG, Reply.HANG, Reply.OK);

        assertThat(client.fetchModifiedSince(Instant.EPOCH)).hasSize(1);
        assertThat(requests).hasValue(3);
        assertThat(sleeps).containsExactly(Duration.ofSeconds(2), Duration.ofSeconds(4));
    }

    @Test
    void truncatedBodiesAreRetried() {
        script(Reply.TRUNCATED, Reply.OK);

        assertThat(client.fetchModifiedSince(Instant.EPOCH)).hasSize(1);
        assertThat(requests).hasValue(2);
    }

    @Test
    void givesUpAfterThreeAttempts() {
        script(Reply.HANG, Reply.HANG, Reply.HANG, Reply.OK);

        assertThatThrownBy(() -> client.fetchModifiedSince(Instant.EPOCH)).isInstanceOf(ResourceAccessException.class);
        assertThat(requests).hasValue(SitgClient.MAX_ATTEMPTS);
        assertThat(sleeps).hasSize(SitgClient.MAX_ATTEMPTS - 1);
    }

    @Test
    void serverErrorsAreStillRetriedOnlyOnce() {
        script(Reply.ERROR_500, Reply.ERROR_500, Reply.OK);

        assertThatThrownBy(() -> client.fetchModifiedSince(Instant.EPOCH)).isInstanceOf(HttpServerErrorException.class);
        assertThat(requests).hasValue(2);
    }

    @Test
    void anIoErrorAfterAServerErrorIsStillRetried() {
        script(Reply.ERROR_500, Reply.HANG, Reply.OK);

        assertThat(client.fetchModifiedSince(Instant.EPOCH)).hasSize(1);
        assertThat(requests).hasValue(3);
    }

    @Test
    void aBodyThatStallsAfterTheHeadersTimesOut() {
        // Headers arrive, then the body stops: the read timeout covers the body too (Spring 7's JDK factory), so the
        // request ends instead of waiting for ever (each stall lasts 5 s: three of them end in < 4 s), and is retried
        // like any I/O error.
        script(Reply.STALLED_BODY, Reply.STALLED_BODY, Reply.STALLED_BODY);

        long started = System.nanoTime();
        assertThatThrownBy(() -> client.fetchModifiedSince(Instant.EPOCH))
                .isInstanceOf(org.springframework.web.client.RestClientException.class)
                .hasRootCauseInstanceOf(IOException.class); // the stream, closed by the timeout
        assertThat(Duration.ofNanos(System.nanoTime() - started)).isLessThan(Duration.ofSeconds(4));
        assertThat(requests).hasValue(SitgClient.MAX_ATTEMPTS);
    }

    @Test
    void unavailableIsRetriedUpToThreeAttempts() {
        script(Reply.ERROR_503, Reply.ERROR_503, Reply.OK);

        assertThat(client.fetchModifiedSince(Instant.EPOCH)).hasSize(1);
        assertThat(requests).hasValue(3);
        assertThat(sleeps).containsExactly(Duration.ofSeconds(2), Duration.ofSeconds(4));
    }

    @Test
    void aLongMaintenanceFailsWithAShortReason() {
        script(Reply.ERROR_503, Reply.ERROR_503, Reply.ERROR_503, Reply.OK);

        assertThatThrownBy(() -> client.fetchModifiedSince(Instant.EPOCH))
                .isInstanceOf(HttpServerErrorException.ServiceUnavailable.class)
                .satisfies(e -> assertThat(Failures.describe(e))
                        .isEqualTo("HttpServerErrorException$ServiceUnavailable: HTTP 503 Service Unavailable"
                                + " (page \"Maintenance\")"));
        assertThat(requests).hasValue(3);
    }

    @Test
    void aRunPastItsDeadlineSendsNoRequest() {
        script(Reply.OK);

        try (RunDeadline deadline = RunDeadline.start(Duration.ZERO)) {
            assertThatThrownBy(() -> client.fetchModifiedSince(Instant.EPOCH))
                    .isInstanceOf(RunDeadline.ExceededException.class)
                    .hasMessageContaining("run deadline of 0 s exceeded before SITG at offset 0 (attempt 1)");
        }
        assertThat(requests).hasValue(0);
    }

    @Test
    void theDeadlineStopsRetriesOfAHangingSource() {
        // Each attempt times out after 500 ms; the deadline (750 ms) passes during the second one, so there is no
        // third attempt although the retry policy would allow it.
        script(Reply.HANG, Reply.HANG, Reply.OK);

        try (RunDeadline deadline = RunDeadline.start(Duration.ofMillis(750))) {
            assertThatThrownBy(() -> client.fetchModifiedSince(Instant.EPOCH))
                    .isInstanceOf(RunDeadline.ExceededException.class);
        }
        assertThat(requests).hasValue(2);
    }

    @Test
    void noDeadlineOutsideARun() {
        try (RunDeadline deadline = RunDeadline.start(Duration.ZERO)) {
            // closed right away
        }
        script(Reply.OK);

        assertThat(client.fetchModifiedSince(Instant.EPOCH)).hasSize(1);
    }

    @Test
    void arcgisErrorBodiesAreNotRetried() {
        script(Reply.ARCGIS_ERROR, Reply.OK);

        assertThatThrownBy(() -> client.fetchModifiedSince(Instant.EPOCH))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("400 Invalid query");
        assertThat(requests).hasValue(1);
        assertThat(sleeps).isEmpty();
    }

    @Test
    void upperCaseFieldNamesAreRead() {
        script(Reply.OK_UPPER_CASE);

        SitgPage.Attributes a = client.fetchModifiedSince(Instant.EPOCH).getFirst().properties();

        assertThat(a.idDossier()).isEqualTo("DP 341189/1");
        assertThat(a.typeDossier()).isEqualTo("DP");
        assertThat(a.typeOperation()).isEqualTo("--");
        assertThat(a.operation()).isEqualTo("Non renseigné");
        assertThat(a.description()).isEqualTo("Surélévation de 2 niveaux");
        assertThat(a.statut()).isEqualTo("INSTRUCTION");
        assertThat(a.dateDepot()).isEqualTo(1759190400000L);
        assertThat(a.dateMaj2()).isEqualTo(1796256000000L);
        assertThat(a.lienSad()).isEqualTo("https://app2.ge.ch/sadconsult/dossier/DP/341189/1");
    }

    @Test
    void aMissingLayerFailsWithAMessageSayingWhatToDo() {
        script(Reply.NOT_FOUND, Reply.OK);

        assertThatThrownBy(() -> client.fetchModifiedSince(Instant.EPOCH))
                .isInstanceOf(SitgSourceException.class)
                .hasMessageContaining("SITG layer not found (HTTP 404)")
                .hasMessageContaining("/layer/0")
                .hasMessageContaining("SITG_DOSSIER_LAYER_URL")
                .hasMessageNotContaining("<html");
        assertThat(requests).hasValue(1);
    }

    @Test
    void anArcgisNotFoundBodyIsAMissingLayerToo() {
        script(Reply.ARCGIS_NOT_FOUND);

        assertThatThrownBy(() -> client.fetchModifiedSince(Instant.EPOCH))
                .isInstanceOf(SitgSourceException.class).hasMessageContaining("SITG layer not found");
    }

    @Test
    void theSchemaCheckAcceptsTheCurrentLayer() {
        script(Reply.LAYER_OK);

        client.checkSchema();

        assertThat(requests).hasValue(1);
    }

    @Test
    void theSchemaCheckRefusesALayerWithoutARequiredField() {
        script(Reply.LAYER_WITHOUT_STATUT);

        assertThatThrownBy(client::checkSchema)
                .isInstanceOf(SitgSourceException.class)
                .hasMessageContaining("SITG schema changed")
                .hasMessageContaining("lacks field(s) [statut]");
    }

    @Test
    void theSchemaCheckRefusesANonPointLayer() {
        script(Reply.LAYER_POLYGON);

        assertThatThrownBy(client::checkSchema)
                .isInstanceOf(SitgSourceException.class).hasMessageContaining("esriGeometryPolygon");
    }

    @Test
    void theSchemaCheckReportsAMissingLayer() {
        script(Reply.NOT_FOUND);

        assertThatThrownBy(client::checkSchema)
                .isInstanceOf(SitgSourceException.class).hasMessageContaining("SITG layer not found (HTTP 404)");
    }

    private void script(Reply... replies) {
        script.addAll(List.of(replies));
    }

    private void acceptLoop() {
        while (!server.isClosed()) {
            try {
                Socket socket = server.accept();
                open.add(socket);
                Thread.ofVirtual().start(() -> serve(socket));
            } catch (IOException closed) {
                return;
            }
        }
    }

    private void serve(Socket socket) {
        try (socket) {
            readRequestHead(socket.getInputStream());
            requests.incrementAndGet();
            Reply reply = script.poll();
            OutputStream out = socket.getOutputStream();
            switch (reply == null ? Reply.OK : reply) {
                case RESET -> socket.setSoLinger(true, 0); // close() now sends RST before any response byte
                case HANG -> Thread.sleep(5_000);
                case STALLED_BODY -> {
                    out.write(head(200, PAGE.length()));
                    out.write(PAGE.substring(0, 40).getBytes(StandardCharsets.UTF_8));
                    out.flush();
                    Thread.sleep(5_000);
                }
                case TRUNCATED -> {
                    out.write(head(200, PAGE.length()));
                    out.write(PAGE.substring(0, 40).getBytes(StandardCharsets.UTF_8));
                    out.flush();
                }
                case ERROR_500 -> write(out, 500, "<html>maintenance</html>");
                case ERROR_503 -> write(out, 503, MAINTENANCE_PAGE);
                case ARCGIS_ERROR -> write(out, 200, """
                        {"error":{"code":400,"message":"Invalid query","details":[]}}""");
                case OK -> write(out, 200, PAGE);
                case OK_UPPER_CASE -> write(out, 200, PAGE_UPPER_CASE);
                case NOT_FOUND -> write(out, 404, NOT_FOUND_PAGE);
                case ARCGIS_NOT_FOUND -> write(out, 200, """
                        {"error":{"code":404,"message":"Service Hosted/SIT_AUTOR_DOSSIER/MapServer not found ","details":[]}}""");
                case LAYER_OK -> write(out, 200, layer("esriGeometryPoint", true));
                case LAYER_WITHOUT_STATUT -> write(out, 200, layer("esriGeometryPoint", false));
                case LAYER_POLYGON -> write(out, 200, layer("esriGeometryPolygon", true));
            }
        } catch (IOException | InterruptedException ignored) {
            // the client gave up on this connection
        }
    }

    private static String layer(String geometryType, boolean withStatut) {
        return "{\"name\":\"SIT_AUTOR_DOSSIER\",\"geometryType\":\"" + geometryType + "\",\"fields\":["
                + LAYER_FIELDS + (withStatut ? ",{\"name\":\"STATUT\",\"type\":\"esriFieldTypeString\"}" : "")
                + "]}";
    }

    private static void readRequestHead(InputStream in) throws IOException {
        List<Integer> last = new ArrayList<>();
        int b;
        while ((b = in.read()) != -1) {
            last.add(b);
            int n = last.size();
            if (n >= 4 && last.get(n - 4) == '\r' && last.get(n - 3) == '\n' && last.get(n - 2) == '\r'
                    && last.get(n - 1) == '\n') {
                return;
            }
        }
    }

    private static void write(OutputStream out, int status, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        out.write(head(status, bytes.length));
        out.write(bytes);
        out.flush();
    }

    private static byte[] head(int status, int contentLength) {
        String reason = switch (status) {
            case 200 -> " OK";
            case 404 -> " Not Found";
            case 503 -> " Service Unavailable";
            default -> " Internal Server Error";
        };
        return ("HTTP/1.1 " + status + reason + "\r\n"
                + "Content-Type: application/json\r\nContent-Length: " + contentLength + "\r\n"
                + "Connection: close\r\n\r\n").getBytes(StandardCharsets.UTF_8);
    }
}
