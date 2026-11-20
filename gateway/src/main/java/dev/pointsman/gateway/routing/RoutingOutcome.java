package dev.pointsman.gateway.routing;

import dev.pointsman.gateway.routing.bandit.BanditStrategy;
import dev.pointsman.gateway.routing.strategy.RoutingDecision;

/**
 * The EXPLICIT routing↔reward correlation carrier — what two static ThreadLocals in
 * {@code BanditStrategy} used to smuggle to the controller ({@code DECISION_ID},
 * {@code CALL_START_MS}), now a value that rides the call chain. One is derived from every
 * {@link RoutingDecision} at selection time and travels to the controller inside a per-request
 * {@link Capture}; reward reporting reads {@link #decisionId()}/{@link #callStartMs()} off it.
 * No per-thread state, no set/clear discipline, nothing to leak across requests on thread reuse
 * or across async hops (single-flight suppliers, {@code @Async} reward dispatch, reactive
 * subscriptions).
 *
 * <h2>Reward eligibility</h2>
 * {@link #decisionId()} is non-null <b>only</b> when the decision was made by the bandit (id is
 * gateway-minted since WP3 1b's in-process sampling). Static
 * strategies (and the bandit's internal fallback) produce decisions whose locally-generated ids
 * must never reach {@code /policy/reward}, so they map to a null {@code decisionId} here and the
 * controller skips reporting, byte-identical to the old null-ThreadLocal behavior.
 *
 * @param decisionId the (gateway-minted, since WP3 1b) decision id for reward correlation
 *                   (build-plan invariant #6), or null when no reward should be reported
 * @param callStartMs wall-clock time the routing decision was made — the latency measurement start
 * @param armId       the arm the request ACTUALLY USED — the sampler's choice, re-recorded by the
 *                    router if a fallback candidate ended up serving (wrong-arm attribution is a
 *                    tested invariant: rewards land on the arm that served, always)
 * @param strategy    which strategy made the decision (bandit vs fallback vs static) — wired now,
 *                    consumed by slice 1c's fallback attribution
 * @param samplingKey the learner key ({@code "{tenant}:{taskType}"}) the bandit sampled under —
 *                    rides to the reward so it can self-describe; null for static strategies
 * @param provenance  how the bandit decided ({@code posterior} vs {@code uniform_prior}, WP3 1c) —
 *                    carried onto the reward wire so the learner knows each reward's origin and
 *                    can weight or exclude blind-period data later without a schema change
 * @param candidateArms the candidate arm ids at decision time — R3's cost component normalizes
 *                    the served arm's cost against THESE alternatives' hypothetical costs
 */
public record RoutingOutcome(String decisionId, long callStartMs, String armId, String strategy,
                             String samplingKey, String provenance,
                             java.util.List<String> candidateArms,
                             /** F03: the decision-time context, carried into every reward event
                              *  of this decision; null for static strategies and pre-F03 shapes. */
                             dev.pointsman.gateway.routing.strategy.DecisionContext decisionContext) {

    /** Pre-F03 shape: no decision context. */
    public RoutingOutcome(String decisionId, long callStartMs, String armId, String strategy,
                          String samplingKey, String provenance, java.util.List<String> candidateArms) {
        this(decisionId, callStartMs, armId, strategy, samplingKey, provenance, candidateArms, null);
    }

    /**
     * Derives the outcome from a strategy's decision. The bandit is the only strategy whose
     * {@code decisionId} is policy-issued and reward-correlatable; every other strategy's id is a
     * local UUID (uniform request-path plumbing, see {@link RoutingDecision}) and maps to null.
     */
    public static RoutingOutcome from(RoutingDecision decision, long callStartMs) {
        return from(decision, callStartMs, null);
    }

    /** Preferred shape: carries the decision-time candidate set for R3's relative-cost component. */
    public static RoutingOutcome from(RoutingDecision decision, long callStartMs,
                                      java.util.List<String> candidateArms) {
        boolean rewardCorrelatable = learned(decision);
        return new RoutingOutcome(
                rewardCorrelatable ? decision.decisionId() : null,
                callStartMs,
                decision.candidate() != null ? decision.candidate().id() : null,
                decision.strategy(),
                decision.samplingKey(),
                decision.provenance(),
                candidateArms,
                decision.context());
    }

    /**
     * Whether a decision was made by a learning sampler, whose id is reward-correlatable and which logs its own
     * decision record: Thompson (1b), LinTS (R5), and quality-guarded when a {@code selection: bandit} profile handed
     * its qualified candidates to Thompson (the sampling key is then set; never otherwise for quality-guarded).
     */
    public static boolean learned(RoutingDecision decision) {
        // Every learner decision carries the key it sampled under; a bandit group with objective: cost does not (its
        // sampler is in-process and the learner never hears of it), and neither does any static strategy.
        return decision.samplingKey() != null
                && (BanditStrategy.NAME.equals(decision.strategy())
                    || dev.pointsman.gateway.routing.bandit.LinTSStrategy.NAME.equals(decision.strategy())
                    || dev.pointsman.gateway.routing.strategy.RoutingStrategies.QUALITY_GUARDED.equals(decision.strategy()));
    }

    /** The same decision with the arm that ACTUALLY served — used when fallback re-routed. */
    public RoutingOutcome withArm(String servedArmId) {
        return new RoutingOutcome(decisionId, callStartMs, servedArmId, strategy, samplingKey,
                provenance, candidateArms, decisionContext);
    }

    /**
     * RT-3 (REQ-S7-04): the serving arm PLUS its reward cost-baseline re-based to the candidate set
     * that was genuinely on the table at the SERVING rung — a fallback serve is judged against the
     * models still viable at its selection, not the stale original set (which included cheaper arms
     * that had already failed). A pure re-attribution of the SELECTION context; it never touches reward.
     */
    public RoutingOutcome withArm(String servedArmId, java.util.List<String> servingCandidateArms) {
        return new RoutingOutcome(decisionId, callStartMs, servedArmId, strategy, samplingKey,
                provenance, servingCandidateArms, decisionContext);
    }

    /**
     * A per-request cell the controller creates and threads down to {@link ModelRouter}; the router
     * records the outcome at decision time, the controller reads it after the call returns. Request
     * lifetime, explicitly owned — never static, never thread-bound. Last write wins, mirroring the
     * old ThreadLocal's overwrite semantics when routing crosses tiers (escalate/downgrade re-decides).
     */
    public static final class Capture {

        private volatile RoutingOutcome value;
        private dev.pointsman.gateway.routing.jev.JevAssessment.Memo jevMemo;

        /** One external assessment, including abstention, across this request's tier decisions. */
        public synchronized dev.pointsman.gateway.routing.jev.JevAssessment.Memo jevMemo() {
            if (jevMemo == null) jevMemo = new dev.pointsman.gateway.routing.jev.JevAssessment.Memo();
            return jevMemo;
        }

        /** REQ-S9-07: the arms that FAILED on this request's ladder walk, as per-attempt outcome
         *  snapshots ({@code withArm(failedArm)}). The controller reports each with the error
         *  penalty; only the serving arm (in {@link #get()}) receives the outcome reward. The
         *  router records; the controller reports — ONE reporting point, no double-penalty. */
        private final java.util.List<RoutingOutcome> failedAttempts =
                java.util.Collections.synchronizedList(new java.util.ArrayList<>());
        /** The ladder walk's state (attempt path, rungs) for S10 disclosure; null = no ladder. */
        private volatile FallbackLadder.LadderState ladder;
        /**
         * Arc G phase 4: the OUTBOUND pool member the serving attempt used, for the ledger's
         * {@code provider_credential_id}. Last write wins, exactly like {@link #value} — the
         * router selects a member before every attempt, so after the walk this holds the one that
         * actually served rather than one that failed and was left behind.
         *
         * <p><b>On the Capture and deliberately NOT on the {@link RoutingOutcome} record.</b> That
         * record is the routing/reward correlation carrier, and the arc's founding ruling is that a
         * credential sits UNDERNEATH the arm: capacity, never quality. Putting a key on the value
         * that travels to reward reporting is precisely the smuggling the ruling forbids, so the
         * capacity fact rides the per-request cell instead and reaches only the ledger.
         *
         * <p>It also has to be here rather than in MDC, which is where the router puts it for the
         * adapter: the streaming ledger write happens in {@code doFinally} on a Reactor thread
         * where the request-bound ThreadLocal is empty. This cell is a plain object and reads
         * correctly from either thread — the same reason the trace id and the receipt stamp are
         * captured and passed rather than looked up.
         */
        private volatile java.util.UUID servedProviderCredential;
        /**
         * The conversation this request belongs to, for session affinity - derived ONCE on the
         * request thread at decision time and read back at the serve point.
         *
         * <p>Here rather than on the {@link RoutingOutcome} record for the reason the credential
         * above is: that record travels to reward reporting, and a conversation key is not a fact
         * about the arm's quality. And here rather than in MDC because the streaming serve point
         * is a Reactor callback where the request-bound ThreadLocal is empty - re-deriving there
         * would silently lose the caller's {@code X-Session-Id} and pin under a body-derived key
         * instead, which is a bug that looks exactly like working.
         *
         * <p>One derivation per request, not one per call site: a writer and a reader deriving a
         * key independently is how a pin quietly stops matching itself.
         */
        private volatile String conversationKey;

        /**
         * Every arm this request decided among or attempted, by arm id (review 17 Oct 2026, F2): the router notes the
         * structured candidate (provider and model) wherever it records an arm id, so a learning observer resolves an
         * outcome's arm without parsing the id. Bounded by the decision's candidates plus the ladder's hops.
         */
        private final java.util.Map<String, dev.pointsman.gateway.routing.strategy.RouteCandidate> arms =
                new java.util.concurrent.ConcurrentHashMap<>();

        /** Notes an arm the request decided among or attempted. No-op for null. */
        public void noteArm(dev.pointsman.gateway.routing.strategy.RouteCandidate candidate) {
            if (candidate != null && candidate.id() != null) {
                arms.putIfAbsent(candidate.id(), candidate);
            }
        }

        /** The noted arm with this id, or null when the router never noted it. */
        public dev.pointsman.gateway.routing.strategy.RouteCandidate arm(String armId) {
            return armId == null ? null : arms.get(armId);
        }

        /** Every noted arm, in arm-id order. */
        public java.util.List<dev.pointsman.gateway.routing.strategy.RouteCandidate> notedArms() {
            return arms.values().stream()
                    .sorted(java.util.Comparator.comparing(dev.pointsman.gateway.routing.strategy.RouteCandidate::id))
                    .toList();
        }

        /** Records the outcome of the (latest) routing decision for this request. */
        public void record(RoutingOutcome outcome) {
            this.value = outcome;
        }

        /** The outcome of this request's routing decision, or null if no decision was made. */
        public RoutingOutcome get() {
            return value;
        }

        /** A failed attempt's arm-bound outcome snapshot (REQ-S9-07). No-op when null. */
        public void recordFailedAttempt(RoutingOutcome failed) {
            if (failed != null) {
                failedAttempts.add(failed);
            }
        }

        public java.util.List<RoutingOutcome> failedAttempts() {
            synchronized (failedAttempts) {
                return java.util.List.copyOf(failedAttempts);
            }
        }

        public void ladder(FallbackLadder.LadderState state) {
            this.ladder = state;
        }

        public FallbackLadder.LadderState ladder() {
            return ladder;
        }

        /** Records the member selected for the attempt about to run. Null clears it — a provider
         *  expressing no credentials has nothing to attribute, and a stale id from a previous rung
         *  would name the wrong account. */
        public void servedProviderCredential(java.util.UUID id) {
            this.servedProviderCredential = id;
        }

        /** The member that served, or null. */
        public java.util.UUID servedProviderCredential() {
            return servedProviderCredential;
        }

        /**
         * N5 (17 Oct 2026): the PROVIDER of the send about to run, recorded by the router at every dispatch - last
         * write wins exactly like the credential above, so after the walk it names the deployment that SERVED (or, on
         * a failure, the last one a send went to). The ledger reads it from here and never re-derives ownership from
         * the registry at settlement: one model behind two providers is two deployments, and the registry row names
         * only one of them. Null = no send was dispatched for this request.
         */
        private volatile String servedProvider;

        public void servedProvider(String provider) {
            this.servedProvider = provider;
        }

        public String servedProvider() {
            return servedProvider;
        }

        /** Whether a provider's stream was actually subscribed for this request. */
        private volatile java.util.UUID physicalAttemptId;
        public void physicalAttemptId(java.util.UUID id) { physicalAttemptId = id; }
        public java.util.UUID physicalAttemptId() {
            if (physicalAttemptId == null) physicalAttemptId = java.util.UUID.randomUUID();
            return physicalAttemptId;
        }

        /** V52: the client request identity, read once on the request thread and carried here so the
         *  streaming settlement (a Reactor thread) writes its row under the same identity. */
        private volatile dev.pointsman.gateway.tenancy.RequestIdentity requestIdentity =
                dev.pointsman.gateway.tenancy.RequestIdentity.NONE;
        public void requestIdentity(dev.pointsman.gateway.tenancy.RequestIdentity identity) {
            this.requestIdentity = identity == null ? dev.pointsman.gateway.tenancy.RequestIdentity.NONE : identity;
        }
        public dev.pointsman.gateway.tenancy.RequestIdentity requestIdentity() { return requestIdentity; }

        /** V52: numbers every physical send of this request 1..n, across retries AND fallback hops. */
        private final java.util.concurrent.atomic.AtomicInteger dispatchSequence =
                new java.util.concurrent.atomic.AtomicInteger();
        public int nextDispatchSequence() { return dispatchSequence.incrementAndGet(); }

        /** V52: the dispatch whose first chunk reached the client (streams); null until then. */
        private volatile dev.pointsman.gateway.tenancy.ProviderDispatch servingDispatch;
        public void servingDispatch(dev.pointsman.gateway.tenancy.ProviderDispatch dispatch) { servingDispatch = dispatch; }
        public dev.pointsman.gateway.tenancy.ProviderDispatch servingDispatch() { return servingDispatch; }
        private volatile dev.pointsman.gateway.registry.RegistrySnapshot pricingSnapshot;
        public void pricingSnapshot(dev.pointsman.gateway.registry.RegistrySnapshot snapshot) { pricingSnapshot = snapshot; }
        public dev.pointsman.gateway.registry.RegistrySnapshot pricingSnapshot() { return pricingSnapshot; }
        private volatile Long admittedPromptTokens;
        public void admittedPromptTokens(long tokens) { this.admittedPromptTokens = tokens; }
        public Long admittedPromptTokens() { return admittedPromptTokens; }
        /** Native usage trust (20 Oct 2026): the output reservation admission made - the floor of an untrusted usage's booking. */
        private volatile Long admittedOutputTokens;
        public void admittedOutputTokens(long tokens) { this.admittedOutputTokens = tokens; }
        public Long admittedOutputTokens() { return admittedOutputTokens; }

        /** AO-R2: the money the SERVING physical attempt reserved (null when its gate reserved nothing). Written by the
         *  router when an attempt serves (sync) or claims the stream (first chunk); read by every booking of it. */
        private volatile java.math.BigDecimal servingReservedCost;
        public void servingReservedCost(java.math.BigDecimal cost) { this.servingReservedCost = cost; }
        public java.math.BigDecimal servingReservedCost() { return servingReservedCost; }

        /** PF-AO-1: the serving physical attempt's identity expectation (what it accepted, what the provider reported);
         *  null when the attempt ran without one (no pinned snapshot). Written when an attempt serves or claims the
         *  stream; read by the stream's dispatch settlement for the reported identity. */
        private volatile dev.pointsman.gateway.proxy.NativeUsageCapture.Expectation servingIdentity;
        public void servingIdentity(dev.pointsman.gateway.proxy.NativeUsageCapture.Expectation e) { this.servingIdentity = e; }
        public dev.pointsman.gateway.proxy.NativeUsageCapture.Expectation servingIdentity() { return servingIdentity; }

        private volatile boolean providerStreamStarted;
        private volatile String startedStreamModel;

        /**
         * Records that this request got as far as subscribing to a provider's stream - the moment
         * after which the vendor may have begun generating, and been paid for it.
         *
         * <p>The reconcile needs this to tell two empty streams apart. A stream that ends with
         * nothing accumulated is either a request that never reached a provider (an exhausted
         * ladder, an eliminated arm) or one where the provider was generating and the gateway
         * could not observe it (a client that went away, a stream that broke before its first
         * chunk was surfaced). The first must be refunded and the second must not, and the
         * signal type alone cannot separate them: both arrive as ON_ERROR.
         */
        public void providerStreamStarted(String model) {
            this.startedStreamModel = model;
            providerStreamStarted();
        }

        public String startedStreamModel() { return startedStreamModel; }

        /** The delivery fact for a stream (review of budget-recovery revision 4): true once any send of this request
         *  left or may have left - a first chunk, an empty completion, a cancel after the send, or a failure that is
         *  not a proven connect-phase refusal. A subscription that started does not by itself mean a send left. */
        private volatile boolean possiblyDelivered;
        public void markPossiblyDelivered() { this.possiblyDelivered = true; }
        public boolean possiblyDelivered() { return possiblyDelivered; }

        /** Ambiguous-send rule (13 Nov 2026): the request ended, before any chunk, on a send whose outcome is UNKNOWN,
         *  and the router refused to resend it (502 upstream_outcome_unknown). The send stays recorded UNKNOWN as
         *  operator exposure; the tenant is not charged for it, so stream settlement releases instead of keeping the
         *  prompt estimate that D-A5 keeps for other sends that left and produced nothing. */
        private volatile boolean terminalOutcomeUnknown;
        public void markTerminalOutcomeUnknown() { this.terminalOutcomeUnknown = true; }
        public boolean terminalOutcomeUnknown() { return terminalOutcomeUnknown; }

        public void providerStreamStarted() {
            this.providerStreamStarted = true;
        }

        public boolean didStartProviderStream() {
            return providerStreamStarted;
        }

        /** Records the conversation key for this request (null when unidentifiable). */
        public void conversationKey(String key) {
            this.conversationKey = key;
        }

        /** The conversation this request belongs to, or null. */
        public String conversationKey() {
            return conversationKey;
        }

        /** The decision's destination boundary (quality-guarded routing), recorded at decision time so the
         *  controller can classify and disclose the SERVED attempt against it. Null for every other strategy. */
        private volatile dev.pointsman.gateway.routing.strategy.RouteConstraint routeConstraint;

        public void routeConstraint(dev.pointsman.gateway.routing.strategy.RouteConstraint constraint) {
            this.routeConstraint = constraint;
        }

        public dev.pointsman.gateway.routing.strategy.RouteConstraint routeConstraint() {
            return routeConstraint;
        }

        /** The request's messages, kept ONLY for a constrained (quality-guarded) decision, so an audit-lane judge can
         *  read the user turns when payload consent is on. Null otherwise; never persisted by this class. */
        private volatile java.util.List<dev.pointsman.gateway.api.dto.ChatMessage> constrainedRequestMessages;

        public void constrainedRequestMessages(java.util.List<dev.pointsman.gateway.api.dto.ChatMessage> messages) {
            this.constrainedRequestMessages = messages;
        }

        public java.util.List<dev.pointsman.gateway.api.dto.ChatMessage> constrainedRequestMessages() {
            return constrainedRequestMessages;
        }
    }
}
