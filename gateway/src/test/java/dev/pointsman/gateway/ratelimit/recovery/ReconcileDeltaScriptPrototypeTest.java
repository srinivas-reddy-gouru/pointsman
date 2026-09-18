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
@DisplayName("reconcile-delta prototype r3: marker <=> applied at every boundary; bounded retention")
class ReconcileDeltaScriptPrototypeTest extends AbstractRedisStrategyTestAccess {

    private static final long RESERVED = 1_000_000L;
    private static final String ACTUAL_DELTA = "-999965";   // actual 35 micros against a 1,000,000 estimate
    private static final long LIFETIME_MS = 3_600_000L;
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

    private String bucketKey(String counterKey, long bucket) {
        return counterKey + ":applied:" + bucket;
    }

    /** The caller's protocol: read server TIME, compute the bucket, declare current and previous bucket keys. */
    private String apply(String counterKey, String op, String delta, long lifetimeMs, long createdMs) {
        String result = "bucket_mismatch";
        for (int attempt = 0; attempt < 3 && result.equals("bucket_mismatch"); attempt++) {   // a boundary between TIME and EVAL: recompute
            long bucket = serverNowMs() / lifetimeMs;
            result = raw.execute(prototype, List.of(counterKey, bucketKey(counterKey, bucket), bucketKey(counterKey, bucket - 1), epoch),
                    op, delta, "1", Long.toString(lifetimeMs), Long.toString(createdMs), Long.toString(bucket));
        }
        return result;
    }

    private String apply(String delta) {
        return apply(counter, opId, delta, LIFETIME_MS, serverNowMs());
    }

    private long counterValue() {
        return Long.parseLong(raw.opsForValue().get(counter));
    }

    private boolean marked(String counterKey, String op) {
        long bucket = serverNowMs() / LIFETIME_MS;
        return Boolean.TRUE.equals(raw.opsForSet().isMember(bucketKey(counterKey, bucket), op))
                || Boolean.TRUE.equals(raw.opsForSet().isMember(bucketKey(counterKey, bucket - 1), op));
    }

    private boolean marked() {
        return marked(counter, opId);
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
    void theDomainIsTenToTheFifteenOnBothSidesAndTheSumIsExact() {
        raw.opsForValue().set(counter, "1000000000000000");
        assertThat(apply("1000000000000000")).isEqualTo("applied");
        assertThat(raw.opsForValue().get(counter)).as("2 x 10^15, exact").isEqualTo("2000000000000000");
        raw.opsForValue().set(counter, "1000000000000001");
        assertThat(apply(counter, UUID.randomUUID() + ":g1", "1", LIFETIME_MS, serverNowMs())).isEqualTo("counter_out_of_domain");
        assertThat(raw.opsForValue().get(counter)).isEqualTo("1000000000000001");
        raw.opsForValue().set(counter, "0005");   // Redis's own parser refuses leading zeros; so does the domain check
        assertThat(apply(counter, UUID.randomUUID() + ":g1", "5", LIFETIME_MS, serverNowMs())).isEqualTo("counter_not_integer");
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
        raw.opsForValue().set(bucketKey(counter, serverNowMs() / LIFETIME_MS), "not-a-set");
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

    // ── retention: buckets expire on their own; boundaries; late replay ──

    @Test
    void retentionIsBoundedUnderContinuousTrafficAcrossSeveralLifetimes() throws Exception {
        long lifetime = 300;
        long start = serverNowMs();
        List<String> bucketsSeen = new ArrayList<>();
        int ops = 0;
        while (serverNowMs() - start < lifetime * 5) {   // five lifetimes of continuous inserts
            String op = UUID.randomUUID() + ":g1";
            assertThat(apply(counter, op, "-1", lifetime, serverNowMs())).isEqualTo("applied");
            ops++;
            String b = bucketKey(counter, serverNowMs() / lifetime);
            if (!bucketsSeen.contains(b)) bucketsSeen.add(b);
            Thread.sleep(5);
        }
        assertThat(bucketsSeen.size()).isGreaterThanOrEqualTo(5);
        Thread.sleep(lifetime * 2 + 100);   // every bucket older than two lifetimes is gone
        long survivors = bucketsSeen.stream().filter(b -> Boolean.TRUE.equals(raw.hasKey(b))).count();
        assertThat(survivors).as("only the last two lifetimes' buckets can remain; %d ops were inserted", ops).isLessThanOrEqualTo(2);
        long members = bucketsSeen.stream().filter(b -> Boolean.TRUE.equals(raw.hasKey(b))).mapToLong(b -> raw.opsForSet().size(b)).sum();
        assertThat(members).isLessThan(ops);
        assertThat(counterValue()).as("every apply landed exactly once").isEqualTo(RESERVED - ops);
    }

    @Test
    void aBoundaryTimeRetryIsStillADuplicateAndALateReplayIsRefused() throws Exception {
        long lifetime = 400;
        // Apply just before a bucket boundary, replay just after it: the previous bucket is checked too.
        long now = serverNowMs();
        long untilBoundary = lifetime - (now % lifetime);
        if (untilBoundary > 60) Thread.sleep(untilBoundary - 60);
        long created = serverNowMs();
        assertThat(apply(counter, opId, ACTUAL_DELTA, lifetime, created)).isEqualTo("applied");
        Thread.sleep(120);   // across the boundary, well inside the lifetime
        assertThat(apply(counter, opId, ACTUAL_DELTA, lifetime, created)).isEqualTo("duplicate");
        assertThat(counterValue()).isEqualTo(35);
        // Past the lifetime the script refuses to decide: the caller must never send it (PRESERVED, fence).
        String late = UUID.randomUUID() + ":g1";
        assertThat(apply(counter, late, "-1", lifetime, serverNowMs() - lifetime - 1)).isEqualTo("too_late");
        assertThat(counterValue()).isEqualTo(35);
        assertThat(marked(counter, late)).isFalse();
    }

    @Test
    void aCallerWhoseBucketIsStaleIsToldToRecomputeAndNothingIsWritten() {
        long bucket = serverNowMs() / LIFETIME_MS;
        String r = raw.execute(prototype, List.of(counter, bucketKey(counter, bucket - 1), bucketKey(counter, bucket - 2), epoch),
                opId, ACTUAL_DELTA, "1", Long.toString(LIFETIME_MS), Long.toString(serverNowMs()), Long.toString(bucket - 1));
        assertThat(r).isEqualTo("bucket_mismatch");
        assertThat(counterValue()).isEqualTo(RESERVED);
    }

    @Test
    void memoryPerMarkerIsMeasuredNotEstimated() {
        // Representative member: "<uuid>:g<generation>" (the counter is implied by the bucket key).
        String bucket = bucketKey(counter, serverNowMs() / LIFETIME_MS);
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
        String orgOp = UUID.randomUUID() + ":g1";
        raw.opsForList().rightPush(orgCounter, "x");
        assertThat(apply(ACTUAL_DELTA)).isEqualTo("applied");
        assertThat(apply(orgCounter, orgOp, ACTUAL_DELTA, LIFETIME_MS, serverNowMs())).isEqualTo("counter_wrongtype");
        raw.delete(orgCounter);
        raw.opsForValue().set(orgCounter, Long.toString(RESERVED));
        assertThat(apply(ACTUAL_DELTA)).isEqualTo("duplicate");
        assertThat(apply(orgCounter, orgOp, ACTUAL_DELTA, LIFETIME_MS, serverNowMs())).isEqualTo("applied");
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
        long bucket = serverNowMs() / LIFETIME_MS;
        try (RedisClient restricted = RedisClient.create(uri(user, "pw"));
             StatefulRedisConnection<String, String> conn = restricted.connect()) {
            Object result = conn.sync().eval(scriptBody("lua/reconcile_delta_prototype.lua"), io.lettuce.core.ScriptOutputType.VALUE,
                    new String[] {counter, bucketKey(counter, bucket), bucketKey(counter, bucket - 1), epoch},
                    opId, delta, "1", Long.toString(LIFETIME_MS), Long.toString(serverNowMs()), Long.toString(bucket));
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
