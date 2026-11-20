package dev.pointsman.gateway.guardrail.settings;

import dev.pointsman.gateway.guardrail.GuardrailMode;
import dev.pointsman.gateway.guardrail.detect.PiiPatterns;
import jakarta.annotation.PostConstruct;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;

/**
 * P5b — the data-plane window onto guardrail DB-truth: an {@link AtomicReference} to an immutable
 * snapshot of the {@code guardrail_settings} rows (the exact {@code ModelRegistry} pattern —
 * {@link #view} is a pure memory read on the hot path, {@link #reload()} swaps atomically).
 *
 * <p><b>Absent row = boot fallback.</b> Every accessor takes the rule's boot {@code *Properties}
 * default and returns it when the DB has no row for that rule (a fresh install's empty table means
 * every rule behaves exactly as today — the DB overrides, never requires). This is what makes the
 * fresh-install path unchanged (M-BOOT-FALLBACK) and what {@code AbstractGuardrail}'s accessors and
 * the ~5 live-facet rules read on EVERY evaluation, so a committed write bites the very next
 * request (M-STALE-READ).
 */
@Component
public class GuardrailSettings {

    private static final Logger log = LoggerFactory.getLogger(GuardrailSettings.class);

    /** One rule's DB-truth view: absent from the map means "no row — use boot". */
    public record RuleView(boolean enabled, GuardrailMode mode, Map<String, Object> params,
                           String tenantPolicy) { }

    private final AtomicReference<Map<String, RuleView>> snapshot = new AtomicReference<>(Map.of());
    private final Object reloadLock = new Object();
    private final GuardrailSettingRepository repo;

    public GuardrailSettings(GuardrailSettingRepository repo) {
        this.repo = repo;
    }

    /** Boot load — never fails the app: an unreadable table leaves the empty snapshot (all boot). */
    @PostConstruct
    void initialLoad() {
        try {
            reload();
        } catch (RuntimeException e) {
            log.warn("guardrail_settings unreadable on boot — every rule stays on its config default: {}",
                    e.toString());
        }
    }

    /** One DB read → one atomic swap. Called at boot and after each committed settings write. */
    @Transactional(readOnly = true)
    public void reload() {
        synchronized (reloadLock) {   // serialized: a stale read never overtakes a fresh one (slice B)
            Map<String, RuleView> fresh = new LinkedHashMap<>();
            for (GuardrailSetting row : repo.findAll()) {
                fresh.put(row.getRuleKey(), new RuleView(row.isEnabled(),
                        GuardrailMode.parse(row.getMode()), row.getParams(), row.getTenantPolicy()));
            }
            snapshot.set(Map.copyOf(fresh));
        }
    }

    private RuleView view(String rule) {
        return snapshot.get().get(rule);
    }

    /** P5c: the operator's per-rule tenant policy — absent row defaults to {@code tighten_only}. */
    public String tenantPolicyFor(String rule) {
        RuleView v = view(rule);
        return v == null || v.tenantPolicy() == null ? "tighten_only" : v.tenantPolicy();
    }

    // ── the boot-fallback accessors (read every evaluation) ─────────────────────

    public boolean enabledFor(String rule, boolean bootDefault) {
        RuleView v = view(rule);
        return v == null ? bootDefault : v.enabled();
    }

    public GuardrailMode modeFor(String rule, GuardrailMode bootDefault) {
        RuleView v = view(rule);
        return v == null ? bootDefault : v.mode();
    }

    /** UX-4: the row's raw stored params (empty when no row) — the descriptor projection serves
     *  stored values from here; SECRET params are filtered out by the caller before serialization
     *  (the projection never echoes a credential). */
    public Map<String, Object> rawParams(String rule) {
        RuleView v = view(rule);
        return v == null ? Map.of() : v.params();
    }

    /** A positive-int param (numeric caps), boot default when the row or key is absent. */
    public int intParam(String rule, String key, int bootDefault) {
        RuleView v = view(rule);
        if (v == null) {
            return bootDefault;
        }
        Object raw = v.params().get(key);
        return raw instanceof Number n ? n.intValue() : bootDefault;
    }

    /** A boolean param (e.g. GR-1 {@code fail_open_on_error}), boot default when the row/key is absent. */
    public boolean boolParam(String rule, String key, boolean bootDefault) {
        RuleView v = view(rule);
        if (v == null) {
            return bootDefault;
        }
        Object raw = v.params().get(key);
        return raw instanceof Boolean b ? b : bootDefault;
    }

    /** A string param (e.g. PII {@code action}), boot default when absent. */
    public String stringParam(String rule, String key, String bootDefault) {
        RuleView v = view(rule);
        if (v == null) {
            return bootDefault;
        }
        Object raw = v.params().get(key);
        return raw instanceof String s && !s.isBlank() ? s : bootDefault;
    }

    /** A string-set param — normalized lower-case; boot default when absent. */
    public Set<String> stringSetParam(String rule, String key, Set<String> bootDefault) {
        RuleView v = view(rule);
        if (v == null || !(v.params().get(key) instanceof List<?> list)) {
            return bootDefault;
        }
        Set<String> out = new LinkedHashSet<>();
        for (Object o : list) {
            if (o != null && !o.toString().isBlank()) {
                out.add(o.toString().trim().toLowerCase(java.util.Locale.ROOT));
            }
        }
        return out;
    }

    /** A PII-type set param — parsed through the closed {@link PiiPatterns} enum; boot default when absent. */
    public Set<PiiPatterns.Type> typesParam(String rule, String key, Set<PiiPatterns.Type> bootDefault) {
        RuleView v = view(rule);
        if (v == null || !(v.params().get(key) instanceof List<?> list)) {
            return bootDefault;
        }
        EnumSet<PiiPatterns.Type> set = EnumSet.noneOf(PiiPatterns.Type.class);
        for (Object o : list) {
            if (o != null) {
                PiiPatterns.parseType(o.toString()).ifPresent(set::add);
            }
        }
        return set.isEmpty() ? bootDefault : set;
    }
}
