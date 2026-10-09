package dev.pointsman.gateway.routing;

import dev.pointsman.gateway.registry.ModelRegistry;
import dev.pointsman.gateway.registry.RegistrySnapshot;
import dev.pointsman.gateway.routing.strategy.RouteCandidate;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

/**
 * Arc G phase 3: selection between a provider's OUTBOUND keys, and the one place the member
 * cooldown key is derived.
 *
 * <h2>Why one component owns both sides</h2>
 * The cooldown WRITE re-keys to the member that served, and the two READERS
 * ({@link HealthFilter} before the strategy, {@link FallbackLadder} per rung) change MEANING from
 * "is this deployment cooled" to "does this deployment have any live member". Both sides move
 * together or neither does: with only the write re-keyed, cooldowns land on members while readers
 * look for deployments, so either nothing is ever excluded or one 429 still removes the whole
 * provider. Putting {@link #cooldownKey} and {@link #available} behind one object is what makes
 * that drift impossible rather than merely unlikely.
 *
 * <h2>A provider that expresses no credentials keeps today's behaviour EXACTLY</h2>
 * An empty pool is not "no capacity" - it is "this provider does not express credentials", which
 * is true of the three code-backed vendors (their key is a Spring AI property, not a row) and of
 * every unit fixture with no registry. Those fall through to the deployment-keyed cooldown, byte
 * for byte. Reading an empty pool as "no live member" would have excluded openai, anthropic and
 * ollama permanently, which is the single most dangerous way this slice could have gone wrong.
 *
 * <h2>Selection: capacity-aware, round-robin tiebreak</h2>
 * Round-robin is the tiebreak among members with headroom, and it is load-bearing rather than
 * decoration. With no per-member limit declared the headroom check returns true by design, so a
 * purely capacity-aware rule degenerates to "always the first member" and hammers one key while
 * the others idle. Since phase 4 a member CAN declare a ceiling ({@code tpm_limit} on its row),
 * and {@link #hasHeadroom} reads it against that member's own tally; a deployment where nobody
 * has declared one is still pure round-robin, which is the same behaviour rather than a
 * degradation of it.
 *
 * <p>When EVERY member is over its ceiling the pool still returns one. A provider limit redirects
 * where a tenant limit refuses: the ceiling is the operator's estimate of what the vendor will
 * take, and the vendor is the one that actually says no. Emptying the pool on an estimate would
 * turn a conservative number into a self-inflicted 503.
 *
 * <h2>What this must never touch</h2>
 * The reward. A key's rate limit is capacity, and capacity is exempt from {@code penalizesArm}
 * ({@code RateLimited} and {@code ProviderBillingExhausted} carry no penalty). Nothing this pool
 * does reaches the bandit. One qualification, ruled in {@code ProviderCallOutcome#penalizesArm}:
 * {@code ContextLengthExceeded} KEEPS its penalty, because a too-small window is a durable fact
 * about the model against the workload, not about a key - it is not capacity and not this
 * pool's concern. The belief surface stays a statement about answer quality - credential health
 * is reported on the capacity meters below instead.
 */
@Component
public class ProviderCredentialPool {

    private static final Logger log = LoggerFactory.getLogger(ProviderCredentialPool.class);

    /** Separates the deployment from the member in a cooldown key. Not ':' - a deployment id is
     *  already {@code provider:model}, and a third colon would make the key ambiguous to read. */
    static final String MEMBER_SEPARATOR = "@";

    private final CooldownCache cooldowns;
    private final Supplier<RegistrySnapshot> snapshots;
    private final ProviderHealthRegistry health;
    private final MeterRegistry meters;

    /** Round-robin cursors, one per deployment. Bounded by the candidate catalogue, which is
     *  operator-sized; a cursor is two words and never expires because the catalogue does not
     *  churn per request. */
    private final ConcurrentHashMap<String, AtomicInteger> cursors = new ConcurrentHashMap<>();
    /** Deployments currently down to their LAST live member, so the WARN fires on the TRANSITION
     *  rather than once per request - the state-change-loud discipline the bandit's blind-serving
     *  latch already uses. */
    private final ConcurrentHashMap<String, Boolean> lastMemberWarned = new ConcurrentHashMap<>();

    @org.springframework.beans.factory.annotation.Autowired
    public ProviderCredentialPool(CooldownCache cooldowns, ModelRegistry registry,
                                  java.util.Optional<ProviderHealthRegistry> health,
                                  MeterRegistry meters) {
        this(cooldowns, registry == null ? () -> null : registry::snapshot,
                health.orElse(null), meters);
    }

    public ProviderCredentialPool(CooldownCache cooldowns, Supplier<RegistrySnapshot> snapshots,
                                  ProviderHealthRegistry health, MeterRegistry meters) {
        this.cooldowns = cooldowns;
        this.snapshots = snapshots == null ? () -> null : snapshots;
        this.health = health;
        this.meters = meters;
    }

    // -- the one derivation -----------------------------------------------------

    /**
     * The cooldown key for one member of one deployment. A null member means the provider
     * expresses no credentials, and the key is the bare deployment id - today's key, unchanged,
     * which is what keeps code-backed vendors and every pre-pool fixture working.
     */
    public static String cooldownKey(String deploymentId, RegistrySnapshot.ProviderCredential member) {
        return member == null || member.id() == null
                ? deploymentId
                : deploymentId + MEMBER_SEPARATOR + member.id();
    }

    // -- the readers ------------------------------------------------------------

    /**
     * Whether this deployment can still be sent to: it has at least one member that is enabled,
     * present and not cooling. This is what {@link HealthFilter} and {@link FallbackLadder} ask
     * INSTEAD OF "is this deployment cooled".
     */
    public boolean available(RouteCandidate candidate) {
        List<RegistrySnapshot.ProviderCredential> pool = poolOf(candidate.providerName());
        if (pool.isEmpty()) {
            return !cooldowns.isOnCooldown(candidate.id());   // no pool expressed: exactly as before
        }
        return !liveMembers(candidate, pool).isEmpty();
    }

    /** The members that could serve this deployment right now, in pool order. */
    public List<RegistrySnapshot.ProviderCredential> liveMembers(RouteCandidate candidate) {
        return liveMembers(candidate, poolOf(candidate.providerName()));
    }

    private List<RegistrySnapshot.ProviderCredential> liveMembers(
            RouteCandidate candidate, List<RegistrySnapshot.ProviderCredential> pool) {
        return pool.stream()
                .filter(m -> m.enabled() && m.present())
                .filter(m -> !cooldowns.isOnCooldown(cooldownKey(candidate.id(), m)))
                .toList();
    }

    // -- selection --------------------------------------------------------------

    /**
     * What one attempt may send with, as ONE observation (review 13, D2), so the three states that {@link #select}'s
     * empty Optional conflates stay apart: the provider has no pool (its adapter uses its single client), a pool
     * member was selected, or a configured pool has NO usable member right now - which must refuse, never fall
     * through to the adapter's default key.
     */
    public sealed interface Selection permits Unpooled, Selected, Unavailable {
    }

    public record Unpooled() implements Selection {
    }

    public record Selected(RegistrySnapshot.ProviderCredential member) implements Selection {
    }

    public record Unavailable() implements Selection {
    }

    /** Whether this deployment's provider expresses a credential pool (one or more member rows). */
    public boolean pooled(RouteCandidate candidate) {
        return !poolOf(candidate.providerName()).isEmpty();
    }

    /**
     * Whether the pool has any member that COULD serve once its cooldown ends (enabled and its secret present). False
     * means no key can serve at all - a configuration state, not a capacity one: the attempt is refused NOT_SENT
     * (review 54 F3), never handed to the adapter's default client.
     */
    public boolean hasUsableMember(RouteCandidate candidate) {
        return poolOf(candidate.providerName()).stream().anyMatch(m -> m.enabled() && m.present());
    }

    public Selection choose(RouteCandidate candidate, int estimatedTokens) {
        List<RegistrySnapshot.ProviderCredential> pool = poolOf(candidate.providerName());
        if (pool.isEmpty()) {
            // no pool: the deployment-keyed cooldown is the only availability there is (available() reads it)
            return available(candidate) ? new Unpooled() : new Unavailable();
        }
        Optional<RegistrySnapshot.ProviderCredential> member = select(candidate, estimatedTokens);
        if (member.isEmpty()) {
            return new Unavailable();
        }
        // a member with no id cannot be named to the adapter: it is the provider's single client
        return member.get().id() == null ? new Unpooled() : new Selected(member.get());
    }

    /**
     * The member to serve this attempt with, or empty when the provider expresses no credentials
     * (nothing to select BETWEEN - the caller uses its single client) or when every member is
     * cooled (the deployment should already have been excluded, and the ladder walks on).
     */
    public Optional<RegistrySnapshot.ProviderCredential> select(RouteCandidate candidate,
                                                                int estimatedTokens) {
        List<RegistrySnapshot.ProviderCredential> pool = poolOf(candidate.providerName());
        if (pool.isEmpty()) {
            return Optional.empty();
        }
        List<RegistrySnapshot.ProviderCredential> live = liveMembers(candidate, pool);
        observe(candidate, pool.size(), live.size());
        if (live.isEmpty()) {
            return Optional.empty();
        }
        // Capacity first, round-robin among the members that have room. When no member declares a
        // limit every member has room, and this is round-robin over the whole live set - which is
        // the correct behaviour for that state rather than a degradation of it.
        List<RegistrySnapshot.ProviderCredential> withRoom = live.stream()
                .filter(m -> hasHeadroom(m, estimatedTokens))
                .toList();
        List<RegistrySnapshot.ProviderCredential> choosable = withRoom.isEmpty() ? live : withRoom;
        int next = cursors.computeIfAbsent(candidate.id(), k -> new AtomicInteger())
                .getAndIncrement();
        return Optional.of(choosable.get(Math.floorMod(next, choosable.size())));
    }

    /**
     * The capacity seam, live since phase 4: does this KEY have room for this request.
     *
     * <p>Read against the MEMBER tally, never the provider-name one. Those are a PROVIDER total,
     * and per-key limits are independent rather than a division of one - reading the provider
     * tally here would cool every member the moment the provider neared its aggregate ceiling,
     * which is precisely the false coupling pools exist to remove. The seam was named in phase 3
     * and left returning true for exactly this reason: there was no member-keyed quantity to read,
     * and the provider-keyed one was the wrong answer rather than an approximate one.
     *
     * <p>A member with no declared ceiling always has room. That is what the operator said by
     * leaving the column null, and it is what makes a deployment nobody has configured behave
     * exactly as it did before this phase - the property every phase of this arc has held.
     *
     * <p>The comparison is {@code headroom >= estimatedTokens}, the same arithmetic
     * {@code ProviderHealthRegistry.isAvailable} applies at the provider level against the same
     * 90-percent threshold. One way of asking the question, two scopes.
     */
    private boolean hasHeadroom(RegistrySnapshot.ProviderCredential member, int estimatedTokens) {
        if (health == null || member.tpmLimit() == null || member.id() == null) {
            return true;
        }
        return health.memberTpmHeadroom(member.id().toString(), member.tpmLimit()) >= estimatedTokens;
    }

    /**
     * The key one member's outbound spend is tallied under - the member's stable id, or null when
     * the provider expresses no credentials and only the provider total moves.
     *
     * <p>Public and here rather than inlined at the router, for the same reason
     * {@link #cooldownKey} is: the write and the read must derive the key the same way or the
     * ceiling silently never binds. The one derivation, one more time.
     */
    public static String tallyKey(RegistrySnapshot.ProviderCredential member) {
        return member == null || member.id() == null ? null : member.id().toString();
    }

    /**
     * The member with this id, whether or not it is currently live. The cooldown write needs it
     * AFTER the call failed, and a 429 is exactly the moment the member stops being live - looking
     * it up through {@link #liveMembers} would find nothing and silently cool the deployment
     * instead, which is the two-sided failure this class exists to make impossible.
     */
    public RegistrySnapshot.ProviderCredential liveOrKnownMember(RouteCandidate candidate, String id) {
        return poolOf(candidate.providerName()).stream()
                .filter(m -> m.id() != null && m.id().toString().equals(id))
                .findFirst().orElse(null);
    }

    /**
     * The pre-pool shape over a CALLER-SUPPLIED cache: no registry, so every provider expresses no
     * credentials and every cooldown is deployment-keyed.
     *
     * <p>The cache is a parameter rather than fabricated here, and that is not a style choice - an
     * earlier draft built its own, so a fixture that cooled ITS cache and asked THIS pool got two
     * different stores and a filter that excluded nothing. That is the writer/reader drift this
     * whole class exists to make impossible, reappearing in the one place it was not being
     * watched for. Sharing the cache is the property; the parameter is what enforces it.
     */
    public static ProviderCredentialPool deploymentOnly(CooldownCache cooldowns) {
        return new ProviderCredentialPool(cooldowns, () -> null, null, null);
    }

    /** Deployment-keyed over a fresh cache - only for fixtures that never cool anything. */
    public static ProviderCredentialPool deploymentOnly() {
        return deploymentOnly(new CooldownCache(java.util.Optional.empty(), 5));
    }

    // -- the write --------------------------------------------------------------

    /**
     * Cools ONE member after a 429 or a 402. Both are facts about an account rather than about the
     * vendor or the model: a drained account says nothing about a funded one, and one key's limit
     * says nothing about another key's. A null member cools the deployment, which is what a
     * provider expressing no credentials has always done.
     */
    public void cooldown(String deploymentId, RegistrySnapshot.ProviderCredential member) {
        cooldown(deploymentId, member, null);
    }

    /**
     * The same write with the provider's own wait, when it said one: the cooldown honours it
     * (under the configured ceiling) instead of the flat default. Null = nothing signalled.
     */
    public void cooldown(String deploymentId, RegistrySnapshot.ProviderCredential member,
                         java.time.Duration providerAsked) {
        cooldowns.cooldown(cooldownKey(deploymentId, member), providerAsked);
        if (member != null && meters != null) {
            Counter.builder("pointsman.provider_credential.cooled")
                    .tag("deployment", deploymentId)
                    .tag("credential", String.valueOf(member.id()))
                    .description("Outbound provider credentials cooled by a 429 or a 402 - capacity, "
                            + "never quality: this never reaches the bandit's posterior")
                    .register(meters)
                    .increment();
        }
    }

    // -- visibility -------------------------------------------------------------

    /**
     * The capacity surface the ruling requires, and deliberately NOT the belief surface: that one
     * answers what the router believes about answer QUALITY, and a cooled key is capacity.
     *
     * <p>The WARN is the signal nothing currently emits, and it is the one that turns "throughput
     * fell" into "you are one key from an outage". State-change-loud: it fires when a pool ENTERS
     * its last-live-member state and once more when it recovers, never per request.
     */
    private void observe(RouteCandidate candidate, int total, int live) {
        if (meters != null) {
            Gauge.builder("pointsman.provider_credential.live",
                            () -> (double) liveMembers(candidate).size())
                    .tag("deployment", candidate.id())
                    .description("Live outbound credentials for this deployment (enabled, present, "
                            + "not cooling) - read against the .total gauge")
                    .register(meters);
            Gauge.builder("pointsman.provider_credential.total",
                            () -> (double) poolOf(candidate.providerName()).size())
                    .tag("deployment", candidate.id())
                    .description("Outbound credentials configured for this deployment")
                    .register(meters);
        }
        boolean onTheEdge = total > 1 && live == 1;
        Boolean warned = lastMemberWarned.get(candidate.id());
        if (onTheEdge && !Boolean.TRUE.equals(warned)) {
            log.warn("[provider-credential] {} is down to its LAST live key of {} - the next 429 "
                    + "takes this deployment out of routing entirely. Capacity, not quality: the "
                    + "router's belief about this model is unaffected and nothing here reaches the "
                    + "posterior.", candidate.id(), total);
            lastMemberWarned.put(candidate.id(), true);
        } else if (!onTheEdge && Boolean.TRUE.equals(warned)) {
            log.info("[provider-credential] {} recovered: {} of {} keys live again",
                    candidate.id(), live, total);
            lastMemberWarned.put(candidate.id(), false);
        }
    }

    // -- the pool ---------------------------------------------------------------

    /**
     * The addressable members of a provider's pool.
     *
     * <p><b>A member with a null id is dropped, and that is a correctness rule rather than a null
     * guard.</b> Everything this class does to a member needs to NAME it: the cooldown key, the
     * metric tag, the cache entry. A member that cannot be named cannot be cooled apart from its
     * siblings and cannot be selected between, so calling it a pool member would be a lie that
     * surfaces later as a wrong exclusion.
     *
     * <p>They exist: the YAML SEED builds provider entries through the pre-pool constructor, which
     * composes a primary from {@code credential_ref} with no row to take an id from. For those the
     * pool is correctly EMPTY - "this provider does not express addressable credentials" - and the
     * deployment-keyed cooldown carries on exactly as it always did. Found the hard way: without
     * this the router NPE'd on {@code member.id().toString()} for every seed-backed request.
     */
    private List<RegistrySnapshot.ProviderCredential> poolOf(String providerName) {
        RegistrySnapshot snapshot = snapshots.get();
        if (snapshot == null) {
            return List.of();
        }
        Map<String, RegistrySnapshot.ProviderEntry> providers = snapshot.providers();
        RegistrySnapshot.ProviderEntry entry = providers == null ? null : providers.get(providerName);
        if (entry == null) {
            return List.of();
        }
        return entry.providerCredentials().stream()
                .filter(m -> m.id() != null)
                .toList();
    }
}
