package dev.pointsman.gateway.guardrail.rules;

import dev.pointsman.gateway.guardrail.ParamDescriptor;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.pointsman.gateway.guardrail.ExternalCallTransport;
import dev.pointsman.gateway.guardrail.ExternalGuardrail;
import dev.pointsman.gateway.guardrail.GuardrailContext;
import dev.pointsman.gateway.guardrail.GuardrailDecision;
import dev.pointsman.gateway.guardrail.GuardrailMode;
import dev.pointsman.gateway.guardrail.Stage;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

import java.util.Set;

/**
 * GR-4 — the {@code log} check: fire the normalized payload at a log URL, never affect traffic.
 *
 * <p><b>MONITOR-only by contract</b> — an ENFORCE log check is meaningless (enforcing what?), so a
 * configured {@code enforce} is REJECTED to MONITOR with a loud boot warning (the Pack-2
 * json-schema loud-misconfiguration idiom: the operator sees the correction the moment it exists).
 * Always returns {@code ALLOW}; a failed or timed-out post THROWS, which in MONITOR is GR-1's
 * fail-open — traffic proceeds and the GR-2 {@code degraded=log:open} disclosure says the sink
 * missed this request. The default timeout is deliberately SHORT ({@value #DEFAULT_LOG_TIMEOUT_MS}
 * ms): pure logging must never meaningfully stall the chain. Ruling G-C: ships
 * {@code enabled:false}.
 */
@Component
public class LogGuardrail extends ExternalGuardrail {

    /** {@code pointsman.guardrails.rules.log}. */
    @ConfigurationProperties("pointsman.guardrails.rules.log")
    public record LogProperties(Boolean enabled, String mode, String url,
                                String authHeaderName, String authHeaderValue, Integer timeoutMs) {
        public LogProperties {
            if (enabled == null) enabled = false;
            if (mode == null || mode.isBlank()) mode = "monitor";
            if (url == null) url = "";
            if (authHeaderName == null || authHeaderName.isBlank()) authHeaderName = "Authorization";
            if (authHeaderValue == null) authHeaderValue = "";
            if (timeoutMs == null || timeoutMs <= 0) timeoutMs = DEFAULT_LOG_TIMEOUT_MS;
        }
    }

    static final int DEFAULT_LOG_TIMEOUT_MS = 1_000;

    private static final Logger log = LoggerFactory.getLogger(LogGuardrail.class);

    private final ObjectMapper mapper = new ObjectMapper();
    private final ExternalCallTransport transport;
    private final String bootUrl;
    private final String bootAuthHeaderName;
    private final String bootAuthHeaderValue;

    public LogGuardrail(LogProperties props, ExternalCallTransport transport) {
        super(props.enabled(), monitorOnly(props.mode()), props.timeoutMs());
        this.transport = transport;
        this.bootUrl = props.url();
        this.bootAuthHeaderName = props.authHeaderName();
        this.bootAuthHeaderValue = props.authHeaderValue();
    }

    /** The MONITOR-only contract, loudly enforced at boot. */
    private static GuardrailMode monitorOnly(String configured) {
        GuardrailMode parsed = GuardrailMode.parse(configured);
        if (parsed == GuardrailMode.ENFORCE) {
            log.warn("log guardrail: mode=enforce is MEANINGLESS for a log-only check (enforcing "
                    + "what?) — rejected to MONITOR. Fix the config to silence this warning.");
            return GuardrailMode.MONITOR;
        }
        return parsed;
    }

    @Override public String name() { return "log"; }

    /** UX-4: same shape family as webhook (GR-4 global-only ruling; the value is a secret). */
    @Override public java.util.List<ParamDescriptor> paramDescriptors() {
        return java.util.List.of(ParamDescriptor.url("url").withDefault(bootUrl),
                ParamDescriptor.string("auth-header-name").withDefault(bootAuthHeaderName),
                ParamDescriptor.secret("auth-header-value",
                        !globalParam("auth-header-value", bootAuthHeaderValue).isBlank()),
                timeoutDescriptor());
    }
    @Override public Set<Stage> stages() { return Set.of(Stage.INPUT, Stage.OUTPUT); }
    @Override public int order() { return 900; }   // dead last — observation, never in anyone's way

    @Override
    public GuardrailDecision inspect(GuardrailContext ctx) {
        String url = globalParam("url", bootUrl);
        if (url == null || url.isBlank()) {
            return GuardrailDecision.ALLOW;
        }
        ObjectNode root = mapper.createObjectNode();
        root.put("stage", ctx.stage() == Stage.OUTPUT ? "output" : "input");
        root.put("tenant", ctx.tenantId());
        root.set("request", mapper.valueToTree(ctx.request()));
        if (ctx.stage() == Stage.OUTPUT && ctx.response() != null) {
            root.set("response", mapper.valueToTree(ctx.response()));
        }
        long t0 = System.nanoTime();
        try {
            transport.post(url, globalParam("auth-header-name", bootAuthHeaderName),
                    globalParam("auth-header-value", bootAuthHeaderValue),
                    root.toString(), effectiveTimeoutMs());
        } finally {
            recordLatency(System.nanoTime() - t0);
        }
        // A transport failure THREW above → MONITOR fail-open + degraded=log:open (GR-1/GR-2).
        // Reaching here = the sink got it; either way the answer for traffic is ALLOW.
        return GuardrailDecision.ALLOW;
    }
}
