package dev.pointsman.gateway.ratelimit.recovery;

import dev.pointsman.gateway.ratelimit.AbstractRedisStrategyTestAccess;
import io.lettuce.core.RedisClient;
import io.lettuce.core.RedisURI;
import io.lettuce.core.api.StatefulRedisConnection;
import io.lettuce.core.api.sync.RedisCommands;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.scripting.support.ResourceScriptSource;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * PROTOTYPE, NOT WIRED: the apply-once adjustment script for cost counters (revision 3), proven at every write
 * boundary against a disposable Redis before any of it reaches gateway admission. Review of revision 2 found a
 * Lua-double "compensation" that left a residual +1/-1 for deltas beyond 2^53, a lost reply after a failed
 * compensation that nobody could detect, and a PEXPIRE that refreshed the whole marker set so retention grew with
 * traffic. The invariant now is MARKER PRESENT <=> VALUE APPLIED, with nothing written at any refusal, and marker
 * buckets that expire on their own.
 */
@DisplayName("reconcile-delta prototype r5: identity fixed at creation; marker <=> applied at every boundary; bounded retention")
class ReconcileDeltaScriptPrototypeTest extends AbstractRedisStrategyTestAccess {

    private static final long RESERVED = 1_000_000L;
    private static final String ACTUAL_DELTA = "-999965";   // actual 35 micros against a 1,000,000 estimate
    private static final long LIFETIME_MS = 3_600_000L;
    private static final long BUCKET_MS = 900_000L;   // the protocol's default bucket width; recorded per operation
    private String tag, counter, epoch, opId;
    private RedisScript<String> prototype, naive;

    @BeforeEach
    void keys() {
        tag = UUID.randomUUID().toString();
        counter = "{" + tag + "}:limitrule:" + UUID.randomUUID() + ":credential=k:2026-09";
        epoch = "{" + tag + "}:budget:epoch";
        opId = UUID.randomUUID() + ":g1";
        prototype = script("lua/reconcile_delta_prototype.lua");
        naive = script("lua/reconcile_delta_naive.lua");
        raw.opsForValue().set(counter, Long.toString(RESERVED));
        raw.opsForHash().put(epoch, "generation", "1");
    }

    private static RedisScript<String> script(String path) {
        DefaultRedisScript<String> s = new DefaultRedisScript<>();
        s.setScriptSource(new ResourceScriptSource(new ClassPathResource(path)));
        s.setResultType(String.class);
        return s;
    }

    /** Server time in ms, the clock every bucket and age decision uses. */
    private long serverNowMs() {
        Long ms = raw.execute((org.springframework.data.redis.core.RedisCallback<Long>) c -> c.serverCommands().time());
        return ms == null ? 0 : ms;
    }

    private String bucketKey(String counterKey, long createdMs, long bucketMs) {
        return counterKey + ":applied:" + (createdMs / bucketMs);
    }

    /** One operation's recorded identity: creation time, lifetime and bucket width, fixed at creation. */
    record Op(String id, long createdMs, long lifetimeMs, long bucketMs) { }

    private Op newOp(long lifetimeMs, long bucketMs) {
        return new Op(UUID.randomUUID() + ":g1", serverNowMs(), lifetimeMs, bucketMs);
    }

    /** The caller's protocol: the marker key is derived from the counter and the operation's recorded parameters. */
    private String apply(String counterKey, Op op, String delta) {
        return raw.execute(prototype, List.of(counterKey, bucketKey(counterKey, op.createdMs(), op.bucketMs()), epoch),
                op.id(), delta, "1", Long.toString(op.lifetimeMs()), Long.toString(op.createdMs()), Long.toString(op.bucketMs()));
    }

    private Op op;

    private String apply(String delta) {
        if (op == null) op = new Op(opId, serverNowMs(), LIFETIME_MS, BUCKET_MS);
        return apply(counter, op, delta);
    }

    private long counterValue() {
        return Long.parseLong(raw.opsForValue().get(counter));
    }

    private boolean marked(String counterKey, Op o) {
        return Boolean.TRUE.equals(raw.opsForSet().isMember(bucketKey(counterKey, o.createdMs(), o.bucketMs()), o.id()));
    }

    private boolean marked() {
        if (op == null) op = new Op(opId, serverNowMs(), LIFETIME_MS, BUCKET_MS);
        return marked(counter, op);
    }

    // ── the reproduction of the revision-1 defect, kept ──

    @Test
    @DisplayName("REPRODUCTION: the naive SADD-then-INCRBY script leaves a marker behind a failed INCRBY, and replay says duplicate")
    void theNaiveScriptPoisonsItsOwnMarker() {
        String applied = counter + ":applied";
        raw.delete(counter);
        raw.opsForList().rightPush(counter, "not-a-counter");
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> raw.execute(naive, List.of(counter, applied), opId, ACTUAL_DELTA))
                .hasStackTraceContaining("WRONGTYPE");
        assertThat(raw.opsForSet().isMember(applied, opId)).isTrue();
        raw.delete(counter);
        raw.opsForValue().set(counter, Long.toString(RESERVED));
        assertThat(raw.execute(naive, List.of(counter, applied), opId, ACTUAL_DELTA)).isEqualTo("duplicate");
        assertThat(counterValue()).as("the adjustment is lost for good").isEqualTo(RESERVED);
    }

    // ── apply once; lost replies ──

    @Test
    void appliesOnceAndALostReplyAfterAppliedReplaysAsADuplicate() {
        assertThat(apply(ACTUAL_DELTA)).isEqualTo("applied");
        assertThat(counterValue()).isEqualTo(35);
        assertThat(marked()).isTrue();
        assertThat(apply(ACTUAL_DELTA)).as("the reply was lost; the replay finds the marker").isEqualTo("duplicate");
        assertThat(counterValue()).isEqualTo(35);
    }

    @Test
    void concurrentReplayersApplyOnceBetweenThem() throws Exception {
        int replayers = 8;
        CountDownLatch go = new CountDownLatch(1);
        AtomicInteger applied = new AtomicInteger(), duplicate = new AtomicInteger();
        List<Thread> threads = new ArrayList<>();
        for (int i = 0; i < replayers; i++) {
            threads.add(Thread.ofVirtual().start(() -> {
                try {
                    go.await();
                } catch (InterruptedException e) {
                    return;
                }
                String r = apply(ACTUAL_DELTA);
                if (r.equals("applied")) applied.incrementAndGet();
                else if (r.equals("duplicate")) duplicate.incrementAndGet();
            }));
        }
        go.countDown();
        for (Thread t : threads) t.join(10_000);
        assertThat(applied.get()).isEqualTo(1);
        assertThat(duplicate.get()).isEqualTo(replayers - 1);
        assertThat(counterValue()).isEqualTo(35);
    }

    // ── the numeric domain, on the strings; the reviewer's reproduction ──

    @Test
    void theReviewersDeltasBeyondTwoToTheFiftyThreeAreRefusedBeforeAnyWriteEvenWhenTheMarkerWriteIsDenied() {
        aclUser("nosadd", io.lettuce.core.protocol.CommandType.SADD);
        for (String delta : List.of("9007199254740993", "-9007199254740993")) {
            raw.opsForValue().set(counter, "0");
            assertThat(evalAs("nosadd", delta)).isEqualTo("delta_out_of_domain");
            assertThat(raw.opsForValue().get(counter)).as("no residual +1/-1: nothing was written").isEqualTo("0");
            assertThat(marked()).isFalse();
        }
    }

    @Test
    void theDomainIsTenToTheFifteenOnBothSidesAndOnTheResult() {
        // The review's reproduction: 10^15 + 1 was accepted by revision 3 and stranded the counter outside the domain
        // it validates against (its duplicate replay and a corrective -1 were both refused). The RESULT is validated.
        raw.opsForValue().set(counter, "1000000000000000");
        assertThat(apply("1")).isEqualTo("result_out_of_domain");
        assertThat(raw.opsForValue().get(counter)).isEqualTo("1000000000000000");
        assertThat(marked()).isFalse();
        assertThat(apply(counter, newOp(LIFETIME_MS, BUCKET_MS), "-1")).as("a corrective adjustment inside the domain applies").isEqualTo("applied");
        assertThat(raw.opsForValue().get(counter)).isEqualTo("999999999999999");
        raw.opsForValue().set(counter, "-1000000000000000");
        assertThat(apply(counter, newOp(LIFETIME_MS, BUCKET_MS), "-1")).isEqualTo("result_out_of_domain");
        assertThat(apply(counter, newOp(LIFETIME_MS, BUCKET_MS), "2000000000000000")).as("the delta itself is out of domain").isEqualTo("delta_out_of_domain");
        raw.opsForValue().set(counter, "1000000000000001");
        assertThat(apply(counter, newOp(LIFETIME_MS, BUCKET_MS), "1")).isEqualTo("counter_out_of_domain");
        assertThat(raw.opsForValue().get(counter)).isEqualTo("1000000000000001");
        raw.opsForValue().set(counter, "0005");   // Redis's own parser refuses leading zeros; so does the domain check
        assertThat(apply(counter, newOp(LIFETIME_MS, BUCKET_MS), "5")).isEqualTo("counter_not_integer");
        assertThat(raw.opsForValue().get(counter)).isEqualTo("0005");
    }

    @Test
    void aNonIntegerCounterOrDeltaRefusesWithoutWriting() {
        raw.opsForValue().set(counter, "12.5");
        assertThat(apply(ACTUAL_DELTA)).isEqualTo("counter_not_integer");
        assertThat(marked()).isFalse();
        raw.opsForValue().set(counter, Long.toString(RESERVED));
        assertThat(apply("abc")).isEqualTo("delta_not_integer");
        assertThat(apply("1e3")).isEqualTo("delta_not_integer");
        assertThat(counterValue()).isEqualTo(RESERVED);
        assertThat(marked()).isFalse();
    }

    // ── types, presence, generation ──

    @Test
    void aWrongTypeCounterRefusesWithoutAMarkerAndAppliesAfterRepair() {
        raw.delete(counter);
        raw.opsForList().rightPush(counter, "x");
        assertThat(apply(ACTUAL_DELTA)).isEqualTo("counter_wrongtype");
        assertThat(marked()).isFalse();
        raw.delete(counter);
        raw.opsForValue().set(counter, Long.toString(RESERVED));
        assertThat(apply(ACTUAL_DELTA)).isEqualTo("applied");
        assertThat(counterValue()).isEqualTo(35);
    }

    @Test
    void aWrongTypeMarkerBucketRefusesBeforeWriting() {
        op = new Op(opId, serverNowMs(), LIFETIME_MS, BUCKET_MS);
        raw.opsForValue().set(bucketKey(counter, op.createdMs(), op.bucketMs()), "not-a-set");
        assertThat(apply(ACTUAL_DELTA)).isEqualTo("marker_wrongtype");
        assertThat(counterValue()).isEqualTo(RESERVED);
    }

    @Test
    void aMissingCounterIsNeverReadAsExpiredAndHarmless() {
        raw.delete(counter);
        assertThat(apply(ACTUAL_DELTA)).isEqualTo("counter_missing");
        assertThat(raw.hasKey(counter)).isFalse();
        assertThat(marked()).isFalse();
    }

    @Test
    void aGenerationMismatchOrMissingEpochAppliesNothingAndDecidesNothing() {
        raw.opsForHash().put(epoch, "generation", "2");
        assertThat(apply(ACTUAL_DELTA)).isEqualTo("generation_mismatch");
        assertThat(counterValue()).isEqualTo(RESERVED);
        assertThat(marked()).isFalse();
        raw.delete(epoch);
        assertThat(apply(ACTUAL_DELTA)).isEqualTo("epoch_missing");
    }

    // ── ACL: each write probed on the exact key before either happens; a lost reply after a refusal is harmless ──

    @Test
    void anAclDenialOfEitherWriteIsFoundByTheProbeAndNothingIsWritten() {
        aclUser("nosadd", io.lettuce.core.protocol.CommandType.SADD);
        aclUser("noincr", io.lettuce.core.protocol.CommandType.INCRBY);
        aclUser("nosrem", io.lettuce.core.protocol.CommandType.SREM);
        assertThat(evalAs("noincr", ACTUAL_DELTA)).startsWith("apply_probe_failed:");
        assertThat(evalAs("nosrem", ACTUAL_DELTA)).startsWith("marker_probe_failed:");
        assertThat(evalAs("nosadd", ACTUAL_DELTA)).startsWith("marker_failed:");
        assertThat(counterValue()).as("nothing written by any of the three").isEqualTo(RESERVED);
        assertThat(marked()).isFalse();
        // The reply to each refusal may be lost: the replay under the normal user is a fresh apply, once.
        assertThat(apply(ACTUAL_DELTA)).isEqualTo("applied");
        assertThat(apply(ACTUAL_DELTA)).isEqualTo("duplicate");
        assertThat(counterValue()).isEqualTo(35);
    }

    // ── identity across configuration changes; mismatched keys ──

    @Test
    @DisplayName("REPRODUCTION of the r3 defect, now refused: a replay under a changed lifetime finds the same marker")
    void aLifetimeChangeBetweenApplyAndReplayIsStillADuplicate() {
        Op created = new Op(opId, serverNowMs(), 3_600_000L, BUCKET_MS);        // created under a 1 h lifetime
        assertThat(apply(counter, created, ACTUAL_DELTA)).isEqualTo("applied");
        assertThat(counterValue()).isEqualTo(35);
        // A replica configured with 2 h replays the operation WITH THE OPERATION'S recorded parameters (the policy):
        Op replayedAsRecorded = new Op(created.id(), created.createdMs(), created.lifetimeMs(), created.bucketMs());
        assertThat(apply(counter, replayedAsRecorded, ACTUAL_DELTA)).isEqualTo("duplicate");
        // and even a replay that passes its OWN longer lifetime finds the marker, because the creation bucket does not
        // depend on the lifetime at all:
        Op replayedWithNewLifetime = new Op(created.id(), created.createdMs(), 7_200_000L, BUCKET_MS);
        assertThat(apply(counter, replayedWithNewLifetime, ACTUAL_DELTA)).isEqualTo("duplicate");
        assertThat(counterValue()).as("never -999930").isEqualTo(35);
    }

    @Test
    void aBucketWidthChangeAppliesToNewOperationsOnlyAndAReplayWithADifferentWidthIsRefusedNotDoubled() {
        Op created = new Op(opId, serverNowMs(), LIFETIME_MS, 900_000L);
        assertThat(apply(counter, created, ACTUAL_DELTA)).isEqualTo("applied");
        // A replay that (wrongly) recomputes the bucket with a new width supplies a key the script derives differently
        // from the same recorded created_ms... unless it also passes the new width. With the recorded width the key
        // matches and the marker is found; with a new width AND the matching key the script cannot know - which is why
        // the width is part of the operation's durable record, never a live setting. Both consistent forms are safe:
        Op sameParams = new Op(created.id(), created.createdMs(), LIFETIME_MS, 900_000L);
        assertThat(apply(counter, sameParams, ACTUAL_DELTA)).isEqualTo("duplicate");
        // An inconsistent call - the recorded width with a key computed from another width - is refused, not applied:
        String wrongKey = bucketKey(counter, created.createdMs(), 1_800_000L);
        String r = raw.execute(prototype, List.of(counter, wrongKey, epoch), created.id(), ACTUAL_DELTA, "1",
                Long.toString(LIFETIME_MS), Long.toString(created.createdMs()), "900000");
        assertThat(r).isEqualTo("marker_key_mismatch");
        assertThat(counterValue()).isEqualTo(35);
    }

    @Test
    void suppliedMarkerKeysAreVerifiedAgainstTheCounterAndTheCreationBucket() {
        Op created = new Op(opId, serverNowMs(), LIFETIME_MS, BUCKET_MS);
        assertThat(apply(counter, created, ACTUAL_DELTA)).isEqualTo("applied");
        long bucket = created.createdMs() / BUCKET_MS;
        for (String key : List.of(
                counter + ":applied:" + (bucket + 1),                       // the right number's neighbour
                counter + ":applied:" + bucket + ":x",                      // a decorated key
                "{" + tag + "}:other:applied:" + bucket,                    // another counter's bucket
                counter + ":applied")) {                                    // revision 2's unbucketed set
            String r = raw.execute(prototype, List.of(counter, key, epoch), created.id(), ACTUAL_DELTA, "1",
                    Long.toString(LIFETIME_MS), Long.toString(created.createdMs()), Long.toString(BUCKET_MS));
            assertThat(r).as(key).isEqualTo("marker_key_mismatch");
        }
        assertThat(counterValue()).as("no key trick applies the adjustment twice").isEqualTo(35);
        assertThat(raw.execute(prototype, List.of(counter, bucketKey(counter, created.createdMs(), BUCKET_MS), epoch), created.id(),
                ACTUAL_DELTA, "1", "0", Long.toString(created.createdMs()), Long.toString(BUCKET_MS))).isEqualTo("bad_parameters");
    }

    // ── revision 5: every command after the first mutation is guarded; reads included ──

    @Test
    @DisplayName("REPRODUCTION of the r4 defect, now refused before any write: a user denied PTTL")
    void aDeniedTtlReadIsRefusedBeforeTheMarkerAndTheReplayAppliesOnce() {
        aclUser("nopttl", io.lettuce.core.protocol.CommandType.PTTL);
        assertThat(evalAs("nopttl", ACTUAL_DELTA)).startsWith("ttl_probe_failed:");
        assertThat(counterValue()).isEqualTo(RESERVED);
        assertThat(marked()).as("revision 4 left the marker here and the replay read duplicate").isFalse();
        assertThat(apply(ACTUAL_DELTA)).as("the lost-reply replay under the normal user").isEqualTo("applied");
        assertThat(counterValue()).isEqualTo(35);
    }

    @Test
    void aDeniedExpiryWriteAfterTheMarkerRemovesTheMarkerAndTheReplayAppliesOnce() {
        aclUser("nopexpire", io.lettuce.core.protocol.CommandType.PEXPIRE);
        assertThat(evalAs("nopexpire", ACTUAL_DELTA)).startsWith("expire_failed:");
        assertThat(counterValue()).isEqualTo(RESERVED);
        assertThat(marked()).as("the marker written before the failed PEXPIRE was removed").isFalse();
        assertThat(apply(ACTUAL_DELTA)).isEqualTo("applied");
        assertThat(apply(ACTUAL_DELTA)).isEqualTo("duplicate");
        assertThat(counterValue()).isEqualTo(35);
    }

    @Test
    void anAppliedAdjustmentAtTheDomainEdgeReplaysAsADuplicateNotAsOutOfDomain() {
        raw.opsForValue().set(counter, "999999999999999");
        assertThat(apply("1")).isEqualTo("applied");
        assertThat(raw.opsForValue().get(counter)).isEqualTo("1000000000000000");
        assertThat(apply("1")).as("the duplicate check precedes the prospective arithmetic").isEqualTo("duplicate");
        assertThat(raw.opsForValue().get(counter)).isEqualTo("1000000000000000");
    }

    // ── retention: buckets expire on their own; boundaries; late replay ──

    @Test
    void retentionStaysBoundedWhileTrafficContinuesAcrossSeveralBuckets() throws Exception {
        long bucketMs = 200, lifetime = 200;   // a bucket lives until its end plus the lifetime: at most three alive
        long start = serverNowMs();
        int ops = 0;
        long maxLive = 0, maxMembers = 0;
        long nextSample = start + bucketMs;
        java.util.Map<Long, Integer> perBucket = new java.util.TreeMap<>();
        while (serverNowMs() - start < bucketMs * 8) {
            Op o = newOp(lifetime, bucketMs);
            assertThat(apply(counter, o, "-1")).isEqualTo("applied");
            ops++;
            perBucket.merge(o.createdMs() / bucketMs, 1, Integer::sum);
            if (serverNowMs() >= nextSample) {   // SAMPLE WHILE TRAFFIC CONTINUES
                long live = perBucket.keySet().stream().filter(b -> Boolean.TRUE.equals(raw.hasKey(counter + ":applied:" + b))).count();
                long members = perBucket.keySet().stream().filter(b -> Boolean.TRUE.equals(raw.hasKey(counter + ":applied:" + b)))
                        .mapToLong(b -> raw.opsForSet().size(counter + ":applied:" + b)).sum();
                maxLive = Math.max(maxLive, live);
                maxMembers = Math.max(maxMembers, members);
                assertThat(live).as("live buckets at sample %d", (nextSample - start) / bucketMs).isLessThanOrEqualTo(3);
                nextSample += bucketMs;
            }
            Thread.sleep(3);
        }
        assertThat(perBucket.size()).isGreaterThanOrEqualTo(7);
        long largestThree = perBucket.values().stream().sorted(java.util.Comparator.reverseOrder()).limit(3).mapToLong(Integer::longValue).sum();
        assertThat(maxMembers).as("%d ops over %d buckets; the live markers never exceeded three buckets' worth", ops, perBucket.size())
                .isLessThanOrEqualTo(largestThree);
        assertThat(maxLive).isLessThanOrEqualTo(3);
        assertThat(counterValue()).isEqualTo(RESERVED - ops);
    }

    @Test
    void aBoundaryTimeRetryIsStillADuplicateAndALateReplayIsRefused() throws Exception {
        long bucketMs = 400, lifetime = 400;
        long now = serverNowMs();
        long untilBoundary = bucketMs - (now % bucketMs);
        if (untilBoundary > 60) Thread.sleep(untilBoundary - 60);
        Op created = new Op(opId, serverNowMs(), lifetime, bucketMs);   // created just before a bucket boundary
        assertThat(apply(counter, created, ACTUAL_DELTA)).isEqualTo("applied");
        Thread.sleep(120);                                              // replayed just after it, inside the lifetime
        assertThat(apply(counter, created, ACTUAL_DELTA)).isEqualTo("duplicate");
        assertThat(counterValue()).isEqualTo(35);
        Op late = new Op(UUID.randomUUID() + ":g1", serverNowMs() - lifetime - 1, lifetime, bucketMs);
        assertThat(apply(counter, late, "-1")).isEqualTo("too_late");
        assertThat(counterValue()).isEqualTo(35);
        assertThat(marked(counter, late)).isFalse();
        Op future = new Op(UUID.randomUUID() + ":g1", serverNowMs() + 120_000, lifetime, bucketMs);
        assertThat(apply(counter, future, "-1")).isEqualTo("created_in_future");
    }

    @Test
    void memoryPerMarkerIsMeasuredNotEstimated() {
        // Representative member: "<uuid>:g<generation>" (the counter is implied by the bucket key).
        String bucket = bucketKey(counter, serverNowMs(), BUCKET_MS);
        for (int i = 0; i < 10_000; i++) raw.opsForSet().add(bucket, UUID.randomUUID() + ":g1");
        Long bytes;
        try (RedisClient client = RedisClient.create(uri(null, null));
             StatefulRedisConnection<String, String> conn = client.connect()) {
            bytes = conn.sync().memoryUsage(bucket);
        }
        assertThat(bytes).isNotNull();
        double perMember = bytes / 10_000.0;
        System.out.printf("MEASURED marker memory: %d bytes for 10,000 members = %.1f bytes/member (redis:7-alpine, sets)%n", bytes, perMember);
        assertThat(perMember).as("recorded in the design's capacity section from this line").isBetween(40.0, 200.0);
    }

    // ── two caps ──

    @Test
    void twoCapsWithOneFailingCompleteTheOtherAndReplayFinishesOnlyTheFailedOne() {
        // One counter_reservation per counter (budget-recovery.md 4.2): distinct ids, distinct operations.
        String orgCounter = "{" + tag + "}:limitrule:" + UUID.randomUUID() + ":org=o:2026-09";
        Op orgOp = newOp(LIFETIME_MS, BUCKET_MS);
        raw.opsForList().rightPush(orgCounter, "x");
        assertThat(apply(ACTUAL_DELTA)).isEqualTo("applied");
        assertThat(apply(orgCounter, orgOp, ACTUAL_DELTA)).isEqualTo("counter_wrongtype");
        raw.delete(orgCounter);
        raw.opsForValue().set(orgCounter, Long.toString(RESERVED));
        assertThat(apply(ACTUAL_DELTA)).isEqualTo("duplicate");
        assertThat(apply(orgCounter, orgOp, ACTUAL_DELTA)).isEqualTo("applied");
        assertThat(counterValue()).isEqualTo(35);
        assertThat(Long.parseLong(raw.opsForValue().get(orgCounter))).isEqualTo(35);
    }

    // ── helpers for the ACL cases ──

    private void aclUser(String name, io.lettuce.core.protocol.CommandType denied) {
        try (RedisClient client = RedisClient.create(uri(null, null));
             StatefulRedisConnection<String, String> admin = client.connect()) {
            RedisCommands<String, String> cmd = admin.sync();
            cmd.aclSetuser(name, io.lettuce.core.AclSetuserArgs.Builder.on().addPassword("pw").allKeys().allCommands().removeCommand(denied));
        }
    }

    private String evalAs(String user, String delta) {
        if (op == null) op = new Op(opId, serverNowMs(), LIFETIME_MS, BUCKET_MS);
        try (RedisClient restricted = RedisClient.create(uri(user, "pw"));
             StatefulRedisConnection<String, String> conn = restricted.connect()) {
            Object result = conn.sync().eval(scriptBody("lua/reconcile_delta_prototype.lua"), io.lettuce.core.ScriptOutputType.VALUE,
                    new String[] {counter, bucketKey(counter, op.createdMs(), op.bucketMs()), epoch},
                    op.id(), delta, "1", Long.toString(op.lifetimeMs()), Long.toString(op.createdMs()), Long.toString(op.bucketMs()));
            return String.valueOf(result);
        }
    }

    private RedisURI uri(String user, String password) {
        RedisURI.Builder b = RedisURI.Builder.redis(host(), port());
        if (user != null) b.withAuthentication(user, password.toCharArray());
        return b.build();
    }

    private static String scriptBody(String path) {
        try {
            return new String(new ClassPathResource(path).getInputStream().readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
        } catch (java.io.IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
    }
}
