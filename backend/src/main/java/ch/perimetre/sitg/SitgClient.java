package ch.perimetre.sitg;

import java.net.http.HttpClient;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.Consumer;
import java.util.function.Supplier;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.RestClient;

@Component
class SitgClient {

    private static final Logger log = LoggerFactory.getLogger(SitgClient.class);

    // The layer, not its /query endpoint: the schema check reads the layer's own description. Configurable
    // (perimetre.sitg.dossier-layer-url, env SITG_DOSSIER_LAYER_URL) because SITG moves layers: until 2026-11 it
    // was .../services/Hosted/SIT_AUTOR_DOSSIER/FeatureServer/0 (frozen after the 2026-11-10 batch, 404 since
    // 2026-12-02).
    static final String SERVICES = "https://vector.sitg.ge.ch/arcgis/rest/services";
    // The fields the importer reads (any letter case: the Hosted layer had them lower-case, the current one
    // upper-case). A layer without one of them is refused before anything is fetched.
    static final List<String> REQUIRED_FIELDS = List.of("id_dossier", "type_dossier", "type_operation", "operation",
            "description", "statut", "date_depot", "date_maj_2", "lien_sad");
    private static final String POINT = "esriGeometryPoint";
    private static final int PAGE_SIZE = 1000;
    private static final Duration TIMEOUT = Duration.ofSeconds(60);
    // Per page: an I/O error is retried up to this many attempts, an HTTP 5xx once (SITG answers bad
    // queries with a 500 maintenance page, which retrying further would not fix).
    static final int MAX_ATTEMPTS = ArcgisRetry.MAX_ATTEMPTS;
    private static final DateTimeFormatter CURSOR_FORMAT =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss").withZone(ZoneOffset.UTC);

    private final String layerUrl;
    private final String queryUrl;
    private final RestClient restClient;
    private final Consumer<Duration> sleeper;

    @Autowired
    SitgClient(@Value("${perimetre.sitg.dossier-layer-url}") String layerUrl) {
        this(layerUrl, TIMEOUT, ArcgisRetry::sleep);
    }

    /** For tests: another URL, a short timeout, and a sleeper that records the backoff instead of waiting. */
    SitgClient(String layerUrl, Duration timeout, Consumer<Duration> sleeper) {
        var requestFactory = new JdkClientHttpRequestFactory(
                HttpClient.newBuilder().connectTimeout(timeout).build());
        requestFactory.setReadTimeout(timeout);
        this.layerUrl = layerUrl.endsWith("/") ? layerUrl.substring(0, layerUrl.length() - 1) : layerUrl;
        this.queryUrl = this.layerUrl + "/query";
        this.restClient = RestClient.builder().requestFactory(requestFactory).build();
        this.sleeper = sleeper;
    }

    /**
     * Reads the layer's description and refuses a layer the importer cannot read: gone (404), not a point
     * layer, or without one of {@link #REQUIRED_FIELDS}. A renamed or dropped field would otherwise import
     * nulls (every statut null = every dossier IGNORE, silently) or skip every feature.
     *
     * @throws SitgSourceException with a message naming what changed
     */
    void checkSchema() {
        LayerInfo layer = ArcgisRetry.call("SITG layer info", 0, sleeper, () -> notFoundAsSourceError(
                () -> restClient.get().uri(layerUrl + "?f=json").retrieve().body(LayerInfo.class)));
        if (layer == null) {
            throw new SitgSourceException("SITG layer " + layerUrl + " returned an empty description");
        }
        if (layer.error() != null) {
            if (layer.error().code() == 404) {
                throw layerNotFound();
            }
            throw new SitgSourceException("SITG layer " + layerUrl + " answered " + layer.error().code() + " "
                    + layer.error().message() + " " + layer.error().details());
        }
        Set<String> present = new TreeSet<>();
        if (layer.fields() != null) {
            layer.fields().forEach(f -> present.add(f.name().toLowerCase(Locale.ROOT)));
        }
        List<String> missing = REQUIRED_FIELDS.stream().filter(f -> !present.contains(f)).toList();
        if (!missing.isEmpty() || !POINT.equals(layer.geometryType())) {
            throw new SitgSourceException("SITG schema changed: layer " + layerUrl
                    + (missing.isEmpty() ? "" : " lacks field(s) " + missing)
                    + (POINT.equals(layer.geometryType()) ? "" : " has geometry " + layer.geometryType() + ", not "
                            + POINT)
                    + "; its fields: " + present + ". Adapt SitgPage/SitgImporter before importing again.");
        }
    }

    /** Fetches every dossier with {@code date_maj_2 >= cursor} and a known deposit date. */
    List<SitgPage.Feature> fetchModifiedSince(Instant cursor) {
        String where = "date_maj_2 >= TIMESTAMP '" + CURSOR_FORMAT.format(cursor) + "' AND date_depot IS NOT NULL";
        List<SitgPage.Feature> features = new ArrayList<>();
        int offset = 0;
        for (int pageNo = 1; ; pageNo++) {
            SitgPage page = fetchPage(where, offset);
            int size = page.features().size();
            log.info("SITG page {} offset={} features={} exceededTransferLimit={}",
                    pageNo, offset, size, page.exceededTransferLimit());
            features.addAll(page.features());
            offset += size;
            if (size == 0 || (size < PAGE_SIZE && !page.exceededTransferLimit())) {
                return features;
            }
        }
    }

    /** One page, retried per {@link ArcgisRetry} (I/O errors up to 3 attempts, an HTTP 5xx once). */
    private SitgPage fetchPage(String where, int offset) {
        return ArcgisRetry.call("SITG", offset, sleeper, () -> requestPage(where, offset));
    }

    private SitgPage requestPage(String where, int offset) {
        SitgPage page = notFoundAsSourceError(() -> restClient.get()
                .uri(queryUrl + "?where={where}&outFields=*&outSR=4326&f=geojson"
                                + "&resultOffset={offset}&resultRecordCount={count}&orderByFields={order}",
                        where, offset, PAGE_SIZE, "objectid ASC")
                .retrieve()
                .body(SitgPage.class));
        if (page == null) {
            throw new IllegalStateException("SITG returned an empty body at offset " + offset);
        }
        if (page.error() != null && page.error().code() == 404) {
            throw layerNotFound();
        }
        if (page.error() != null) {
            throw new IllegalStateException("SITG query failed at offset " + offset + ": "
                    + page.error().code() + " " + page.error().message() + " " + page.error().details());
        }
        if (page.features() == null) {
            throw new IllegalStateException("SITG response has no features array at offset " + offset);
        }
        return page;
    }

    // A 404 comes with SITG's whole HTML error page, which said "Hosted/SIT_AUTOR_DOSSIER/MapServer not found"
    // for 9 days in job_run.error_message without saying what to do.
    private <T> T notFoundAsSourceError(Supplier<T> request) {
        try {
            return request.get();
        } catch (HttpClientErrorException.NotFound e) {
            throw layerNotFound();
        }
    }

    private SitgSourceException layerNotFound() {
        return new SitgSourceException("SITG layer not found (HTTP 404): " + layerUrl + ". SITG moved or removed"
                + " SIT_AUTOR_DOSSIER; find it under " + SERVICES + "?f=json and set SITG_DOSSIER_LAYER_URL"
                + " (perimetre.sitg.dossier-layer-url) to the layer's URL, e.g. " + SERVICES
                + "/SIT_AUTOR_DOSSIER/FeatureServer/0");
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    record LayerInfo(String name, String geometryType, List<Field> fields, SitgPage.Error error) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    record Field(String name, String type) {
    }
}
