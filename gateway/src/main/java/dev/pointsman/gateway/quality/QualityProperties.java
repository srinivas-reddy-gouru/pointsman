package dev.pointsman.gateway.quality;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * Quality-guarded routing settings ({@code pointsman.quality.*}). Everything is OFF by default, every number has
 * a unit in its name and a bound enforced here, at bind time, so a bad value refuses startup by name instead of
 * surfacing as behaviour. There is deliberately no quality threshold in this class: thresholds belong to an
 * operator's evaluation spec for one task profile, never to a global default.
 *
 * <p>Documented key by key in {@code docker/.env.example} and {@code docs/how-to/quality-guarded-routing.md};
 * binding from YAML and from environment variables is pinned by {@code QualityPropertiesBindingTest}.
 *
 * @param enabled              the master switch. Off: no strategy bean, no snapshot job, no receipts; a group naming
 *                             {@code quality-guarded} refuses startup.
 * @param snapshotRefreshMs    how often the active policy is re-read into the in-memory snapshot, milliseconds
 *                             [1000, 300000]. Selection never waits for it.
 * @param receiptTtlHours      how long a quality receipt accepts late evidence, hours [1, 2160].
 * @param submissionsPerMinute per-API-key, per-instance limit on evidence submissions [1, 6000].
 * @param maxEvidenceRefChars  the longest opaque evidence reference accepted, characters [16, 2048]. A reference,
 *                             never a payload.
 * @param maxBatchRows         the largest sealed evaluation batch accepted, rows [1, 200000].
 * @param maxPolicyBytes       the largest policy document accepted, bytes [1024, 1048576].
 * @param audit                bounded audit-job execution (S5).
 * @param aux                  the operator-funded auxiliary account (S5).
 * @param judge                the optional external judge adapter (S5); never on by default.
 * @param observation          decision-only observation and alternative generation (S6).
 * @param cascade              the bounded, disabled-by-default cascade (S7).
 */
@ConfigurationProperties(prefix = "pointsman.quality")
public record QualityProperties(
        @DefaultValue("false") boolean enabled,
        @DefaultValue("10000") long snapshotRefreshMs,
        @DefaultValue("168") int receiptTtlHours,
        @DefaultValue("60") int submissionsPerMinute,
        @DefaultValue("256") int maxEvidenceRefChars,
        @DefaultValue("20000") int maxBatchRows,
        @DefaultValue("262144") int maxPolicyBytes,
        @DefaultValue Audit audit,
        @DefaultValue Aux aux,
        @DefaultValue Judge judge,
        @DefaultValue Observation observation,
        @DefaultValue Cascade cascade) {

    public QualityProperties {
        bound("pointsman.quality.snapshot-refresh-ms", snapshotRefreshMs, 1_000, 300_000);
        bound("pointsman.quality.receipt-ttl-hours", receiptTtlHours, 1, 2_160);
        bound("pointsman.quality.submissions-per-minute", submissionsPerMinute, 1, 6_000);
        bound("pointsman.quality.max-evidence-ref-chars", maxEvidenceRefChars, 16, 2_048);
        bound("pointsman.quality.max-batch-rows", maxBatchRows, 1, 200_000);
        bound("pointsman.quality.max-policy-bytes", maxPolicyBytes, 1_024, 1_048_576);
        audit = audit == null ? new Audit(false, 256, 1, 1, 0.0, 30) : audit;
        aux = aux == null ? new Aux(false, null, 0, 0, 0, 0, 0, 0, 60_000, null) : aux;
        judge = judge == null ? new Judge(false, null, null, 30_000, 8_192, 1, false) : judge;
        observation = observation == null ? new Observation(false, false, 0.0, 0) : observation;
        cascade = cascade == null ? new Cascade(false, 1, 0, null, null, 30_000) : cascade;
        if (cascade.enabled()) {
            // The cascade releases only verified answers and pays for its escalation from the operator account, so
            // each prerequisite is named here rather than discovered as a refusal on the first request.
            if (!enabled) {
                throw new IllegalArgumentException("pointsman.quality.cascade.enabled requires pointsman.quality.enabled");
            }
            if (!aux.enabled()) {
                throw new IllegalArgumentException("pointsman.quality.cascade.enabled requires an enabled operator "
                        + "account (pointsman.quality.aux.enabled): an escalation is never charged to a tenant");
            }
            if (cascade.groups().isEmpty()) {
                throw new IllegalArgumentException("pointsman.quality.cascade.groups must name at least one "
                        + "quality-guarded group when the cascade is enabled");
            }
            if (cascade.maxStageMicros() == 0) {
                throw new IllegalArgumentException("pointsman.quality.cascade.max-stage-micros must be set when the "
                        + "cascade is enabled (no implicit escalation ceiling)");
            }
            dev.pointsman.gateway.quality.cascade.CascadeVerifier.parse(cascade.verifier());
        }
    }

    /** The defaults, for fixtures and for a context that binds nothing. */
    public static QualityProperties defaults() {
        return new QualityProperties(false, 10_000, 168, 60, 256, 20_000, 262_144, null, null, null, null, null);
    }

    /**
     * @param enabled        whether audit jobs are created at all.
     * @param queueSize      in-memory audit queue capacity, jobs [1, 10000]; full = the job is DROPPED and counted.
     * @param workers        concurrent audit workers [1, 8].
     * @param retryAttempts  extra attempts per job after the first [0, 3].
     * @param sampleRate     the audit lane's fixed inclusion probability per eligible decision [0, 1]; decided
     *                       BEFORE the outcome is known.
     * @param retentionDays  how long finished audit-job rows are kept, days [1, 365].
     */
    public record Audit(@DefaultValue("false") boolean enabled, @DefaultValue("256") int queueSize,
                        @DefaultValue("1") int workers, @DefaultValue("1") int retryAttempts,
                        @DefaultValue("0.0") double sampleRate, @DefaultValue("30") int retentionDays) {
        public Audit {
            bound("pointsman.quality.audit.queue-size", queueSize, 1, 10_000);
            bound("pointsman.quality.audit.workers", workers, 1, 8);
            bound("pointsman.quality.audit.retry-attempts", retryAttempts, 0, 3);
            probability("pointsman.quality.audit.sample-rate", sampleRate);
            bound("pointsman.quality.audit.retention-days", retentionDays, 1, 365);
        }
    }

    /**
     * The operator-funded account that pays for classifier, judge, audit and alternative-generation attempts.
     * Limits are FLEET-WIDE: they live in one Postgres row and every reservation is a conditional update.
     *
     * @param enabled                 whether auxiliary attempts may be admitted at all.
     * @param accountId               the operator's account name; required when enabled.
     * @param maxCalls                calls admitted over the account's life [0, 10_000_000].
     * @param maxSpendMicros          spend ceiling INCLUDING reserved and unknown exposure, micro-USD [0, 10^12].
     * @param maxUnknownMicros        stop threshold for unresolved (possibly billed) exposure, micro-USD [0, 10^12].
     * @param maxConcurrent           auxiliary attempts in flight across the fleet [0, 256].
     * @param maxAttemptMicros        the ceiling on ONE attempt's computed upper-bound cost, micro-USD [0, 10^9]. Each
     *                                attempt reserves its own bound (prompt bytes + the enforced output cap at the row's
     *                                prices, {@code AuxBounds}); a bound above this, or no bound at all, is refused
     *                                before dispatch.
     * @param reservationMicros       RETIRED (review 07, R2): a fixed reservation did not cover what an attempt could
     *                                cost. Setting it refuses startup; use {@code max-attempt-micros}.
     * @param reservationTimeoutMs    after this, an unsettled reservation becomes UNKNOWN exposure [1000, 3600000].
     * @param boundedAdapters         adapter types whose per-token billing the auxiliary cost bound is declared to fit
     *                                (review 10, C5; default {@code openai,openai_compatible}). An auxiliary attempt to a
     *                                provider of any other adapter type is refused before sending.
     */
    public record Aux(@DefaultValue("false") boolean enabled, String accountId,
                      @DefaultValue("0") long maxCalls, @DefaultValue("0") long maxSpendMicros,
                      @DefaultValue("0") long maxUnknownMicros, @DefaultValue("0") int maxConcurrent,
                      @DefaultValue("0") long maxAttemptMicros,
                      @DefaultValue("0") long reservationMicros, @DefaultValue("60000") long reservationTimeoutMs,
                      java.util.List<String> boundedAdapters) {
        public Aux {
            if (reservationMicros != 0) {
                throw new IllegalArgumentException("pointsman.quality.aux.reservation-micros is retired: an attempt now "
                        + "reserves its own computed cost bound; set pointsman.quality.aux.max-attempt-micros (the "
                        + "per-attempt ceiling) and remove reservation-micros");
            }
            bound("pointsman.quality.aux.max-attempt-micros", maxAttemptMicros, 0, 1_000_000_000L);
            boundedAdapters = boundedAdapters == null || boundedAdapters.isEmpty()
                    ? java.util.List.copyOf(dev.pointsman.gateway.quality.auxiliary.AuxBounds.DEFAULT_ADAPTERS.stream().sorted().toList())
                    : boundedAdapters.stream().map(String::trim).filter(a -> !a.isEmpty()).toList();
            bound("pointsman.quality.aux.max-calls", maxCalls, 0, 10_000_000);
            bound("pointsman.quality.aux.max-spend-micros", maxSpendMicros, 0, 1_000_000_000_000L);
            bound("pointsman.quality.aux.max-unknown-micros", maxUnknownMicros, 0, 1_000_000_000_000L);
            bound("pointsman.quality.aux.max-concurrent", maxConcurrent, 0, 256);
            bound("pointsman.quality.aux.reservation-timeout-ms", reservationTimeoutMs, 1_000, 3_600_000);
            if (enabled && (accountId == null || accountId.isBlank())) {
                throw new IllegalArgumentException("pointsman.quality.aux.account-id is required when the auxiliary "
                        + "account is enabled; auxiliary spend is never charged to a tenant implicitly");
            }
            if (enabled && (maxCalls == 0 || maxSpendMicros == 0 || maxConcurrent == 0 || maxAttemptMicros == 0)) {
                throw new IllegalArgumentException("pointsman.quality.aux: an enabled account needs explicit "
                        + "max-calls, max-spend-micros, max-concurrent and max-attempt-micros (no implicit limits)");
            }
            if (enabled && maxAttemptMicros > maxSpendMicros) {
                throw new IllegalArgumentException("pointsman.quality.aux.max-attempt-micros (" + maxAttemptMicros
                        + ") exceeds max-spend-micros (" + maxSpendMicros + "): no attempt could ever be admitted at it");
            }
        }
    }

    /**
     * The optional judge. There is no default provider or model: an operator names both, and the adapter sends
     * only through the gateway's configured provider abstraction, never with ambient credentials.
     *
     * @param enabled          off by default; on requires provider, model and an enabled auxiliary account.
     * @param provider         the registry provider name the judge call uses.
     * @param model            the registry model id the judge call uses.
     * @param timeoutMs        per judge call, milliseconds [1000, 120000].
     * @param maxEvidenceChars the bounded, redacted evidence handed to the judge, characters [256, 65536].
     * @param maxConcurrent    judge calls in flight from this instance [1, 16].
     * @param payloadConsent   whether request/response content may be captured for assessment at all. Off: no
     *                         content leaves the request path, so the judge has nothing to read and abstains.
     */
    public record Judge(@DefaultValue("false") boolean enabled, String provider, String model,
                        @DefaultValue("30000") int timeoutMs, @DefaultValue("8192") int maxEvidenceChars,
                        @DefaultValue("1") int maxConcurrent, @DefaultValue("false") boolean payloadConsent) {
        public Judge {
            bound("pointsman.quality.judge.timeout-ms", timeoutMs, 1_000, 120_000);
            bound("pointsman.quality.judge.max-evidence-chars", maxEvidenceChars, 256, 65_536);
            bound("pointsman.quality.judge.max-concurrent", maxConcurrent, 1, 16);
            if (enabled && (provider == null || provider.isBlank() || model == null || model.isBlank())) {
                throw new IllegalArgumentException("pointsman.quality.judge: enabling the judge requires an explicit "
                        + "provider and model; there is no default judge");
            }
        }
    }

    /**
     * @param decisionOnly        record what quality-guarded selection WOULD choose for groups on other strategies,
     *                            without changing anything served.
     * @param alternativeAnswers  generate a second answer from the would-be choice. A separate permission: it
     *                            spends the auxiliary account and needs payload consent.
     * @param alternativeRate     share of eligible decisions given an alternative answer [0, 0.1].
     * @param maxAlternativesPerMinute per-instance ceiling on alternative attempts [0, 600].
     */
    public record Observation(@DefaultValue("false") boolean decisionOnly,
                              @DefaultValue("false") boolean alternativeAnswers,
                              @DefaultValue("0.0") double alternativeRate,
                              @DefaultValue("0") int maxAlternativesPerMinute) {
        public Observation {
            if (!(alternativeRate >= 0.0 && alternativeRate <= 0.1)) {
                throw new IllegalArgumentException("pointsman.quality.observation.alternative-rate must be in [0, 0.1], got "
                        + alternativeRate);
            }
            bound("pointsman.quality.observation.max-alternatives-per-minute", maxAlternativesPerMinute, 0, 600);
        }
    }

    /**
     * The bounded cascade (S7): EXPERIMENTAL, off by default, synchronous text only. The primary answer of a listed
     * group is held, checked by a deterministic verifier and released only on ACCEPT; on REJECT or ABSTAIN one
     * escalation to the profile's baseline runs (operator-funded) and is released only if it, too, is accepted.
     *
     * @param enabled             off by default; requires {@code pointsman.quality.enabled}, an enabled auxiliary
     *                            account, at least one group, a verifier and a stage ceiling.
     * @param maxEscalations      at most this many escalations per request [1, 1] - one, by design.
     * @param maxStageMicros      the ceiling on the escalation stage's UPPER-BOUND cost, micro-USD [0, 10^9]. An
     *                            escalation whose bound exceeds it, or cannot be bounded, is refused.
     * @param groups              the quality-guarded groups (route keys) the cascade applies to. Streams and
     *                            requests declaring tools to these groups are refused before any provider call.
     * @param verifier            {@code json-object}, {@code json-fields:<f,...>} or {@code exact-choice:<A|B|...>}.
     * @param escalationTimeoutMs per escalation call, milliseconds [1000, 120000].
     */
    public record Cascade(@DefaultValue("false") boolean enabled, @DefaultValue("1") int maxEscalations,
                          @DefaultValue("0") long maxStageMicros, java.util.List<String> groups, String verifier,
                          @DefaultValue("30000") int escalationTimeoutMs) {
        public Cascade {
            bound("pointsman.quality.cascade.max-escalations", maxEscalations, 1, 1);
            bound("pointsman.quality.cascade.max-stage-micros", maxStageMicros, 0, 1_000_000_000L);
            bound("pointsman.quality.cascade.escalation-timeout-ms", escalationTimeoutMs, 1_000, 120_000);
            groups = groups == null ? java.util.List.of()
                    : groups.stream().map(String::trim).filter(g -> !g.isEmpty()).toList();
        }
    }

    static void bound(String key, long value, long min, long max) {
        if (value < min || value > max) {
            throw new IllegalArgumentException(key + " must be in [" + min + ", " + max + "], got " + value);
        }
    }

    static void probability(String key, double value) {
        if (!(value >= 0.0 && value <= 1.0)) {
            throw new IllegalArgumentException(key + " must be a finite probability in [0, 1], got " + value);
        }
    }
}
