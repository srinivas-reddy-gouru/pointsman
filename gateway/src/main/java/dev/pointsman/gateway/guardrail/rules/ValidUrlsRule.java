package dev.pointsman.gateway.guardrail.rules;

import dev.pointsman.gateway.guardrail.ParamDescriptor;
import dev.pointsman.gateway.api.dto.ChatChoice;
import dev.pointsman.gateway.guardrail.AbstractGuardrail;
import dev.pointsman.gateway.guardrail.GuardrailContext;
import dev.pointsman.gateway.guardrail.GuardrailDecision;
import dev.pointsman.gateway.guardrail.GuardrailMode;
import dev.pointsman.gateway.guardrail.Stage;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import org.springframework.boot.context.properties.ConfigurationProperties;

import java.net.InetAddress;
import java.net.URI;
import java.net.UnknownHostException;
import java.util.LinkedHashSet;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * GR-3 Pack 2 — {@code valid-urls}: fires when the response contains a URL that doesn't hold up —
 * malformed, or (when {@code resolve:true}, the default) whose host does not DNS-resolve.
 *
 * <p><b>Deliberately DNS-resolution-only — there is NO probe mode, not even as a disabled param</b>
 * (the batch ruling): a URL found in model output is attacker-influenceable, so an HTTP probe from
 * the gateway is SSRF-shaped, and the egress guard such a probe would need does not exist at HEAD.
 * Probe mode is deferred in the plan doc JOINTLY with the egress-guard design it depends on.
 *
 * <p><b>Honest network wording:</b> zero outbound HTTP connections — but DNS queries DO leave the
 * box, so resolution is TIME-BUDGETED ({@code resolve-budget-ms}, default 2000, request-wide,
 * live-editable like every param here) and COUNT-CAPPED ({@code max-urls}, default 10). Two
 * couldn't-run conditions THROW into GR-1's ruled fail-behavior (effective-ENFORCE → 503
 * {@code guardrail_unavailable}; MONITOR → fail-open + the GR-2 degraded disclosure) rather than
 * inventing a private policy:
 * <ul>
 *   <li><b>blown budget</b> — a slow resolver IS "the check couldn't run"; and</li>
 *   <li><b>cap overflow</b> — more URLs than {@code max-urls} means the check could not do its
 *       WHOLE job. Silently validating the first N would let an attacker stuff clean links ahead
 *       of a bad one; can't-validate ⇒ don't-pass-unvalidated is what enforce means.</li>
 * </ul>
 *
 * <p><b>The resolver is a SEAM, not a static call</b> (the LinTS-RNG / RpmBurn-clock lesson, DNS
 * form): production defaults to {@link InetAddress#getByName}; the pins inject a deterministic
 * fake — the estate never performs a real DNS lookup. {@code order()} places this LAST in the
 * output chain (the only output rule doing network I/O). Ruling G-C: ships {@code enabled:false}.
 */
@Component
public class ValidUrlsRule extends AbstractGuardrail {

    /** {@code pointsman.guardrails.rules.valid-urls}. */
    @ConfigurationProperties("pointsman.guardrails.rules.valid-urls")
    public record ValidUrlsProperties(Boolean enabled, String mode, Boolean resolve,
                                      Integer maxUrls, Integer resolveBudgetMs) {
        public ValidUrlsProperties {
            if (enabled == null) enabled = false;
            if (mode == null || mode.isBlank()) mode = "enforce";
            if (resolve == null) resolve = true;
            if (maxUrls == null || maxUrls <= 0) maxUrls = 10;
            if (resolveBudgetMs == null || resolveBudgetMs <= 0) resolveBudgetMs = 2_000;
        }
    }

    /** The DNS seam: injectable so tests are deterministic and the estate does zero real DNS. */
    @FunctionalInterface
    public interface HostResolver {
        /** True when {@code host} resolves. May block — always called under the budget. */
        boolean resolves(String host);
    }

    static final HostResolver SYSTEM_DNS = host -> {
        try {
            InetAddress.getByName(host);   // DNS ONLY — never a connection (the zero-outbound-HTTP pin)
            return true;
        } catch (UnknownHostException e) {
            return false;
        }
    };

    private static final Pattern URL = Pattern.compile("https?://[^\\s)\\]}>\"']+");

    private final boolean bootResolve;
    private final int bootMaxUrls;
    private final int bootBudgetMs;
    private final HostResolver resolver;

    @Autowired
    public ValidUrlsRule(ValidUrlsProperties props) {
        this(props, SYSTEM_DNS);
    }

    /** Test seam: a deterministic resolver (instant-false, latch-blocked, …). */
    public ValidUrlsRule(ValidUrlsProperties props, HostResolver resolver) {
        super(props.enabled(), GuardrailMode.parse(props.mode()));
        this.bootResolve = props.resolve();
        this.bootMaxUrls = props.maxUrls();
        this.bootBudgetMs = props.resolveBudgetMs();
        this.resolver = resolver;
    }

    @Override public String name() { return "valid-urls"; }

    /** UX-4: ALL THREE live (resolve-budget-ms was corrected to live in GR-3 - the build prompt's
     *  "split" example is stale; this rule no longer splits, and the descriptor states source). */
    @Override public java.util.List<ParamDescriptor> paramDescriptors() {
        return java.util.List.of(ParamDescriptor.bool("resolve").withDefault(bootResolve),
                ParamDescriptor.boundedInt("max-urls", 1, 1000).withDefault(bootMaxUrls),
                ParamDescriptor.boundedInt("resolve-budget-ms", 1, 30_000).withDefault(bootBudgetMs));
    }
    @Override public Set<Stage> stages() { return Set.of(Stage.OUTPUT); }
    @Override public int order() { return 400; }   // LAST: the only output rule doing network I/O

    @Override
    public GuardrailDecision inspect(GuardrailContext ctx) {
        if (ctx.response() == null || ctx.response().choices() == null) {
            return GuardrailDecision.ALLOW;
        }
        boolean resolve = settings() == null ? bootResolve : settings().boolParam(name(), "resolve", bootResolve);
        int maxUrls = settings() == null ? bootMaxUrls : settings().intParam(name(), "max-urls", bootMaxUrls);
        int budgetMs = settings() == null ? bootBudgetMs
                : settings().intParam(name(), "resolve-budget-ms", bootBudgetMs);

        Set<String> urls = new LinkedHashSet<>();
        boolean overflow = false;
        for (ChatChoice choice : ctx.response().choices()) {
            String content = choice.message() == null ? null : choice.message().content();
            if (content == null) {
                continue;
            }
            Matcher m = URL.matcher(content);
            while (m.find()) {
                if (urls.size() >= maxUrls && !urls.contains(m.group())) {
                    overflow = true;   // an unchecked URL exists — the check cannot do its whole job
                    break;
                }
                urls.add(m.group());
            }
        }
        if (overflow) {
            // Ruled: silent-partial is the dishonest option — an attacker could stuff max-urls clean
            // links ahead of a bad one. Couldn't-fully-run → GR-1's fail-behavior decides.
            throw new IllegalStateException("valid-urls: more URLs than max-urls - check could not cover them all");
        }
        if (urls.isEmpty()) {
            return GuardrailDecision.ALLOW;
        }
        // Parse checks are pure — all of them first, no I/O.
        for (String url : urls) {
            if (host(url) == null) {
                return new GuardrailDecision.Block("guardrail_violation",
                        "response contains a malformed URL");   // never echo the URL — it IS model output
            }
        }
        if (!resolve) {
            return GuardrailDecision.ALLOW;
        }
        return resolveAll(urls, budgetMs);
    }

    /**
     * DNS under ONE request-wide budget, bounding the CALLER including the throw path: on
     * timeout/exit we {@code shutdownNow()} and ABANDON — never await — because
     * {@code InetAddress.getByName} is a blocking native call that interruption cannot stop, and a
     * try-with-resources {@code close()} would block until the OS resolver gave up, un-bounding
     * exactly the wall time the budget protects. An orphaned virtual thread parked in DNS is cheap
     * and finishes harmlessly in the background.
     */
    private GuardrailDecision resolveAll(Set<String> urls, int budgetMs) {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(budgetMs);
        ExecutorService lookups = Executors.newVirtualThreadPerTaskExecutor();
        try {
            for (String url : urls) {
                String host = host(url);
                long remainingMs = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime());
                if (remainingMs <= 0) {
                    throw new IllegalStateException("valid-urls resolve budget exhausted");
                }
                Future<Boolean> f = lookups.submit(() -> resolver.resolves(host));
                try {
                    if (!f.get(remainingMs, TimeUnit.MILLISECONDS)) {
                        return new GuardrailDecision.Block("guardrail_violation",
                                "response contains a URL whose host does not resolve");
                    }
                } catch (TimeoutException e) {
                    throw new IllegalStateException("valid-urls resolve budget exhausted (slow resolver)");
                } catch (ExecutionException e) {
                    throw new IllegalStateException("valid-urls resolution failed: "
                            + e.getClass().getSimpleName());
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException("valid-urls resolution interrupted");
                }
            }
            return GuardrailDecision.ALLOW;
        } finally {
            lookups.shutdownNow();   // abandon, never await (see method Javadoc)
        }
    }

    private static String host(String url) {
        try {
            String h = URI.create(url).getHost();
            return h == null || h.isBlank() ? null : h;
        } catch (IllegalArgumentException e) {
            return null;
        }
    }
}
