package dev.pointsman.gateway.observability;

import com.fasterxml.jackson.databind.JsonNode;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

/**
 * The gateway-side Prometheus query client (P4b, Option A): the browser NEVER talks to
 * Prometheus — the gateway issues PromQL server-side and returns SHAPED JSON. Prometheus is an
 * optional backend (absent in docker-compose.minimal and on plain dev boxes), so absence is a
 * DESIGNED state: every failure mode (connection refused, timeout, non-success envelope)
 * surfaces as {@link PrometheusUnavailableException}, which the controller renders as a
 * structured {@code available:false} — never a 500, never a broken chart.
 */
@Component
public class PrometheusClient {

    private final RestClient rest;
    private final String baseUrl;

    public PrometheusClient(String baseUrl) { this(baseUrl, 2000, 3000); }

    @org.springframework.beans.factory.annotation.Autowired
    public PrometheusClient(
            @Value("${pointsman.observability.prometheus.url:http://localhost:9090}") String baseUrl,
            @Value("${pointsman.prometheus.connect-timeout-ms:2000}") long connectTimeoutMs,
            @Value("${pointsman.prometheus.read-timeout-ms:3000}") long readTimeoutMs) {
        if (connectTimeoutMs < 1 || readTimeoutMs < 1)
            throw new IllegalArgumentException("pointsman.prometheus connect-timeout-ms and read-timeout-ms must be positive");
        this.baseUrl = baseUrl;
        SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(Duration.ofMillis(connectTimeoutMs));
        factory.setReadTimeout(Duration.ofMillis(readTimeoutMs));
        this.rest = RestClient.builder().baseUrl(baseUrl).requestFactory(factory).build();
    }

    public String baseUrl() {
        return baseUrl;
    }

    /** One (t, v) sample; {@code v} is finite (NaN samples are dropped at parse time). */
    public record Point(long t, double v) { }

    /** A labeled instant result (e.g. per-model spend). */
    public record LabeledValue(String label, double v) { }

    /** An instant-query scalar: the FIRST series' value, or null when the result is empty/NaN. */
    public Double queryScalar(String promql) {
        JsonNode result = call("/api/v1/query", promql, null, null, null);
        if (result.isEmpty()) {
            return null;
        }
        double v = result.get(0).path("value").path(1).asDouble(Double.NaN);
        return Double.isFinite(v) ? v : null;
    }

    /** An instant query grouped by ONE label — e.g. {@code sum by (model) (…)}. */
    public List<LabeledValue> queryByLabel(String promql, String label) {
        JsonNode result = call("/api/v1/query", promql, null, null, null);
        List<LabeledValue> out = new ArrayList<>();
        for (JsonNode series : result) {
            double v = series.path("value").path(1).asDouble(Double.NaN);
            if (Double.isFinite(v)) {
                out.add(new LabeledValue(series.path("metric").path(label).asText("(none)"), v));
            }
        }
        return out;
    }

    /** A range query's FIRST series as points; NaN samples dropped (empty gaps stay gaps). */
    public List<Point> queryRange(String promql, Instant start, Instant end, int stepSeconds) {
        JsonNode result = call("/api/v1/query_range", promql, start, end, stepSeconds);
        List<Point> out = new ArrayList<>();
        if (result.isEmpty()) {
            return out;
        }
        for (JsonNode sample : result.get(0).path("values")) {
            double v = sample.path(1).asDouble(Double.NaN);
            if (Double.isFinite(v)) {
                out.add(new Point(sample.path(0).asLong(), v));
            }
        }
        return out;
    }

    /** Issues the query; returns {@code data.result}. Every failure → unavailable. */
    private JsonNode call(String path, String promql, Instant start, Instant end, Integer step) {
        try {
            // Build a fully-encoded java.net.URI: PromQL braces would otherwise be read as
            // URI-TEMPLATE variables by the UriBuilder ("Illegal character in query"), and a
            // raw string would fail on the quotes. URLEncoder + URI.create sidesteps both.
            StringBuilder qs = new StringBuilder(path).append("?query=")
                    .append(java.net.URLEncoder.encode(promql, java.nio.charset.StandardCharsets.UTF_8));
            if (start != null) {
                qs.append("&start=").append(start.getEpochSecond())
                        .append("&end=").append(end.getEpochSecond())
                        .append("&step=").append(step);
            }
            JsonNode body = rest.get().uri(java.net.URI.create(baseUrl + qs))
                    .retrieve().body(JsonNode.class);
            if (body == null || !"success".equals(body.path("status").asText())) {
                throw new PrometheusUnavailableException(
                        "Prometheus at " + baseUrl + " answered with a non-success envelope");
            }
            return body.path("data").path("result");
        } catch (PrometheusUnavailableException e) {
            throw e;
        } catch (Exception e) {
            throw new PrometheusUnavailableException(
                    "Prometheus at " + baseUrl + " is unreachable: " + e.getMessage());
        }
    }

    /** Absence is a designed state — the controller maps this to {@code available:false}. */
    public static final class PrometheusUnavailableException extends RuntimeException {
        public PrometheusUnavailableException(String message) {
            super(message);
        }
    }
}
