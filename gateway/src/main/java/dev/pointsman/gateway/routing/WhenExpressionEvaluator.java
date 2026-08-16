package dev.pointsman.gateway.routing;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.expression.Expression;
import org.springframework.expression.spel.standard.SpelExpressionParser;
import org.springframework.expression.spel.support.SimpleEvaluationContext;
import org.springframework.stereotype.Component;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Evaluates the {@code when:} SpEL condition on a {@link dev.pointsman.gateway.config.RoutingProperties.ModelGroup}.
 *
 * <h2>SpEL context variables</h2>
 * <ul>
 *   <li>{@code #model} — the requested model / group name (String)</li>
 *   <li>{@code #tenantId} — the resolved tenant ({@code "_anon"} when auth is disabled)</li>
 *   <li>{@code #headers} — the HTTP request headers as {@code Map<String,String>} (header names are
 *       lower-cased by Tomcat; access with lower-case keys, e.g. {@code #headers['x-priority']})</li>
 * </ul>
 *
 * <h2>Example YAML</h2>
 * <pre>
 * groups:
 *   premium-chat:
 *     when: "#headers['x-priority'] == 'high' or #tenantId == 'premium-corp'"
 *     strategy: priority
 *     candidates: ...
 * </pre>
 *
 * <h2>Fail-open semantics</h2>
 * <p>If the SpEL expression fails to parse or evaluate (type error, null reference, etc.) the group is
 * treated as <b>non-matching</b> (returns {@code false}) and a WARN is logged. This avoids a bad
 * expression taking down the entire gateway — the request falls through to the next group or the
 * provider-by-rules fallback.
 *
 * <h2>Thread safety</h2>
 * <p>Compiled {@link Expression} objects are cached in a {@link ConcurrentHashMap} — safe for
 * concurrent access. The number of distinct {@code when:} expressions is bounded by the YAML config
 * (typically &lt;100), so no eviction is needed.
 */
@Component
public class WhenExpressionEvaluator {

    private static final Logger log = LoggerFactory.getLogger(WhenExpressionEvaluator.class);

    private final SpelExpressionParser parser = new SpelExpressionParser();
    private final ConcurrentHashMap<String, Expression> cache = new ConcurrentHashMap<>();

    /**
     * Returns {@code true} when {@code whenExpression} evaluates to {@code true} against the
     * given request context, or when {@code whenExpression} is blank (no condition → always matches).
     */
    public boolean matches(String whenExpression,
                           Map<String, String> headers,
                           String tenantId,
                           String model) {
        if (whenExpression == null || whenExpression.isBlank()) {
            return true;   // no condition → unconditional match
        }
        try {
            Expression expr = cache.computeIfAbsent(whenExpression, parser::parseExpression);
            SimpleEvaluationContext ctx = SimpleEvaluationContext
                    .forReadOnlyDataBinding()
                    .withInstanceMethods()
                    .build();
            ctx.setVariable("headers",  headers  != null ? headers  : Map.of());
            ctx.setVariable("tenantId", tenantId != null ? tenantId : "_anon");
            ctx.setVariable("model",    model    != null ? model    : "");
            Boolean result = expr.getValue(ctx, Boolean.class);
            return Boolean.TRUE.equals(result);
        } catch (Exception ex) {
            log.warn("SpEL when-expression evaluation failed [expr='{}', model='{}']: {} — skipping group",
                    whenExpression, model, ex.getMessage());
            return false;   // fail-open: skip this group, let the request fall through
        }
    }
}
