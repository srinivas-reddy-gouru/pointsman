package dev.pointsman.gateway;

import org.springframework.boot.web.client.RestTemplateBuilder;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.client.ClientHttpRequestInterceptor;

/**
 * KI-2's companion seam — a STRUCTURAL SIMPLIFICATION, deliberately not a fix (see
 * {@code docs/known-issues.md} § KI-2): every {@code TestRestTemplate} in the estate sends
 * {@code Connection: close} on the JDK request factory, so no test ever reuses a pooled
 * keep-alive connection.
 *
 * <p>The reasoning is the RNG-supplier / TestClock family's: per-request API tests get ZERO
 * value from connection reuse, and the JVM-wide keep-alive cache is ambient shared state
 * spanning ~90 cached Spring contexts and their recycled ephemeral ports. Removing a mechanism
 * the tests never needed stands on its own merits — if KI-2 recurs regardless, the reuse
 * hypothesis is falsified, which is recorded evidence, not a wasted change.
 *
 * <p>Lives on the TEST classpath in the application's root package, so every
 * {@code @SpringBootTest} context component-scans it; Boot's TestRestTemplate customizer
 * honors the context's {@code RestTemplateBuilder} bean (no production RestTemplateBuilder
 * consumer exists — verified at HEAD). WebClient/WebTestClient consumers are untouched.
 */
@Configuration(proxyBeanMethods = false)
public class TestClientNoReuse {

    /** Identity-pinned by the wiring test: the one interceptor that forbids reuse. */
    public static final ClientHttpRequestInterceptor CONNECTION_CLOSE = (request, body, execution) -> {
        request.getHeaders().set("Connection", "close");
        return execution.execute(request, body);
    };

    /** The interceptor and NOTHING else — the first cut of this seam also forced the JDK request
     *  factory and broke four auth-contract pins (HttpURLConnection returns null error streams on
     *  401, where Boot's test-tuned factory delivers the envelope; the estate caught it before
     *  commit). Removing reuse needs only the header; the factory stays Boot's choice. */
    @Bean
    RestTemplateBuilder testRestTemplateBuilder() {
        return new RestTemplateBuilder().additionalInterceptors(CONNECTION_CLOSE);
    }
}
