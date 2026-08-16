package dev.pointsman.gateway.guardrail.detect;

import dev.pointsman.gateway.guardrail.ExternalCallTransport;
import dev.pointsman.gateway.guardrail.settings.GuardrailSettings;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * GR-5 — the engine switch: {@code pointsman.guardrails.pii.engine: regex|presidio}, default
 * {@code regex} (Ruling G-C: an unconfigured deployment is byte-identical — the estate proves it).
 * A misconfigured presidio selection (no analyzer URL) is a LOUD boot error, not a silent regex
 * fallback: an operator who selected presidio believes Presidio is classifying — a quiet downgrade
 * would be the json-schema lying-config case with higher stakes.
 */
@Configuration
public class PiiEngineConfig {

    private static final Logger log = LoggerFactory.getLogger(PiiEngineConfig.class);

    @Bean
    public PiiEngine piiEngine(ExternalCallTransport transport, GuardrailSettings settings,
                               io.micrometer.core.instrument.MeterRegistry meters,
                               @Value("${pointsman.guardrails.pii.engine:regex}") String engine,
                               @Value("${pointsman.guardrails.pii.presidio.url:}") String analyzerUrl,
                               @Value("${pointsman.guardrails.pii.presidio.api-key:}") String apiKey,
                               @Value("${pointsman.guardrails.pii.presidio.api-key-header:X-API-Key}") String apiKeyHeader,
                               @Value("${pointsman.guardrails.pii.presidio.timeout-ms:3000}") int timeoutMs) {
        if ("presidio".equalsIgnoreCase(engine)) {
            if (analyzerUrl == null || analyzerUrl.isBlank()) {
                throw new IllegalStateException("pointsman.guardrails.pii.engine=presidio but "
                        + "pointsman.guardrails.pii.presidio.url is not set — refusing to boot rather than "
                        + "silently downgrading to regex (you selected Presidio; a quiet fallback would "
                        + "mean you believe Presidio is classifying and it isn't)");
            }
            log.info("PII engine: presidio (analyzer={}, timeout={}ms)", analyzerUrl, timeoutMs);
            return new PresidioEngine(transport, settings, analyzerUrl, apiKey, apiKeyHeader, timeoutMs, meters);
        }
        log.info("PII engine: regex (the byte-identical default)");
        return new RegexEngine();
    }
}
