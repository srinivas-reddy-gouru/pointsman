package dev.pointsman.gateway.control;

import dev.pointsman.gateway.core.store.LimitRuleSnapshot;
import dev.pointsman.gateway.core.store.PolicyValueSnapshot;
import dev.pointsman.gateway.guardrail.settings.GuardrailSettings;
import dev.pointsman.gateway.guardrail.settings.GuardrailTenantSettings;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.util.concurrent.atomic.AtomicLong;

/**
 * The four control-plane snapshots as ONE reloadable unit (multi-instance slice A, finding M-1).
 *
 * <p>{@link LimitRuleSnapshot} (read on every admission), {@link PolicyValueSnapshot} (read by the
 * allow-set shadow), {@link GuardrailSettings} and {@link GuardrailTenantSettings} (read on every
 * guardrail evaluation) are each an AtomicReference loaded at boot and swapped by a {@code reload()}
 * whose only callers were local after-commit hooks. On N instances a control write took effect on
 * one: the counters were shared and moved correctly everywhere, but N-1 instances compared them
 * against a stale ceiling, and a guardrail flipped to enforce armed one instance - which also did
 * not buffer the stream, so the two paths diverged.
 *
 * <p>ONE version, ONE channel, all four reloaded together - ruled over four versions because these
 * writes are rare and a reload is four whole-table reads of operator-sized tables (rules, policy
 * values, two settings tables); finer reloads would buy nothing measurable and cost four times the
 * machinery. The version held here is what the {@link ControlReconciler} compares against the
 * {@code control_version} row every minute, the missed-message backstop.
 *
 * <p>Each collaborator is nullable so hand-built fixtures can carry the one they test; a missing
 * snapshot is skipped, and a reload that throws is logged and does not stop the others (the
 * registry's fail-static posture: a stale snapshot beats no snapshot).
 */
@Component
public class ControlPlaneSnapshots {

    private static final Logger log = LoggerFactory.getLogger(ControlPlaneSnapshots.class);

    private final LimitRuleSnapshot rules;
    private final PolicyValueSnapshot policies;
    private final GuardrailSettings guardrails;
    private final GuardrailTenantSettings tenantGuardrails;
    private final AtomicLong version = new AtomicLong(0);

    public ControlPlaneSnapshots(LimitRuleSnapshot rules, PolicyValueSnapshot policies,
                                 GuardrailSettings guardrails, GuardrailTenantSettings tenantGuardrails) {
        this.rules = rules;
        this.policies = policies;
        this.guardrails = guardrails;
        this.tenantGuardrails = tenantGuardrails;
    }

    /** Quality-guarded routing's policy snapshot: present only when {@code pointsman.quality.enabled}. It rides the
     *  same version and channel, so a promotion or rollback reaches every instance, not only the one that wrote it. */
    private volatile dev.pointsman.gateway.quality.policy.QualityPolicySnapshot qualityPolicy;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setQualityPolicy(dev.pointsman.gateway.quality.policy.QualityPolicySnapshot qualityPolicy) {
        this.qualityPolicy = qualityPolicy;
    }

    /** Reload all four (and the quality policy when present) and remember the version this instance now reflects. */
    public void reloadAll(long controlVersion) {
        reload("limit_rules", rules == null ? null : rules::reload);
        reload("policy_value", policies == null ? null : policies::reload);
        reload("guardrail_settings", guardrails == null ? null : guardrails::reload);
        reload("guardrail_tenant_settings", tenantGuardrails == null ? null : tenantGuardrails::reload);
        var quality = qualityPolicy;
        reload("quality_policy", quality == null ? null : quality::refresh);
        version.set(controlVersion);
    }

    /** The control-plane version this instance's snapshots reflect (0 until the first reload). */
    public long version() {
        return version.get();
    }

    private static void reload(String what, Runnable reload) {
        if (reload == null) {
            return;
        }
        try {
            reload.run();
        } catch (RuntimeException e) {
            log.warn("control-plane reload of {} failed - that snapshot stays on its last good state "
                    + "(the reconciler retries within its interval): {}", what, e.toString());
        }
    }
}
