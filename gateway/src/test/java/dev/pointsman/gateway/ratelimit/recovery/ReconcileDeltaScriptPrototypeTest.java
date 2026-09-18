package dev.pointsman.gateway.ratelimit.recovery;

import dev.pointsman.gateway.ratelimit.AbstractRedisStrategyTestAccess;
import io.lettuce.core.RedisClient;
import io.lettuce.core.RedisURI;
import io.lettuce.core.api.StatefulRedisConnection;
import io.lettuce.core.api.sync.RedisCommands;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.core.io.ClassPathResource;
import org.springframework.scripting.support.ResourceScriptSource;

import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * PROTOTYPE, NOT WIRED: the apply-once adjustment script for cost counters, proven at every write boundary against
 * a disposable Redis before any of it reaches gateway admission (review of 18 September, P1: the design's
 * SADD-then-INCRBY left a marker behind a failed INCRBY, and replay then read "duplicate" for an adjustment that
 * never happened). The first test reproduces that defect with the naive script; the rest pin the invariant on the
 * prototype: no boundary records an unapplied operation as complete, none leaves an applied one unrecorded.
 */
@DisplayName("reconcile-delta prototype: apply at most once, record only what was applied")
class ReconcileDeltaScriptPrototypeTest extends AbstractRedisStrategyTestAccess {

    private static final long RESERVED = 1_000_000L;
    private static final String ACTUAL_DELTA = "-999965";   // actual 35 micros against a 1,000,000 estimate
    private String tag, counter, applied, epoch, opId;
    private RedisScript<String> prototype, naive;

    @BeforeEach
    void keys() {
        tag = UUID.randomUUID().toString();
        counter = "{" + tag + "}:limitrule:" + UUID.randomUUID() + ":credential=k:2026-09";
        applied = counter + ":applied";
        epoch = "{" + tag + "}:budget:epoch";
        opId = UUID.randomUUID() + ":g1:cost";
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

    private String apply(String delta) {
        return raw.execute(prototype, List.of(counter, applied, epoch), opId, delta, "1", "3600000");
    }

    private long counterValue() {
        return Long.parseLong(raw.opsForValue().get(counter));
    }

    private boolean marked() {
        return Boolean.TRUE.equals(raw.opsForSet().isMember(applied, opId));
    }

    // ── the reproduction ──

    @Test
    @DisplayName("REPRODUCTION: the naive SADD-then-INCRBY script leaves a marker behind a failed INCRBY, and replay says duplicate")
    void theNaiveScriptPoisonsItsOwnMarker() {
        raw.delete(counter);
        raw.opsForList().rightPush(counter, "not-a-counter");   // WRONGTYPE for INCRBY
        org.assertj.core.api.Assertions.assertThatThrownBy(() ->
                raw.execute(naive, List.of(counter, applied), opId, ACTUAL_DELTA))
                .hasStackTraceContaining("WRONGTYPE");
        assertThat(marked()).as("the marker survived the failed apply").isTrue();
        raw.delete(counter);
        raw.opsForValue().set(counter, Long.toString(RESERVED));   // the operator repairs the counter
        assertThat(raw.execute(naive, List.of(counter, applied), opId, ACTUAL_DELTA)).isEqualTo("duplicate");
        assertThat(counterValue()).as("the adjustment is lost for good: still the estimate").isEqualTo(RESERVED);
    }

    // ── the prototype, boundary by boundary ──

    @Test
    void appliesOnceAndReplayIsADuplicateWithTheValueUntouched() {
        assertThat(apply(ACTUAL_DELTA)).isEqualTo("applied");
        assertThat(counterValue()).isEqualTo(35);
        assertThat(marked()).isTrue();
        assertThat(apply(ACTUAL_DELTA)).as("a lost acknowledgement replays as a duplicate").isEqualTo("duplicate");
        assertThat(counterValue()).isEqualTo(35);
        assertThat(raw.getExpire(applied)).as("the marker set carries the ttl").isGreaterThan(0);
    }

    @Test
    void aWrongTypeCounterRefusesWithoutAMarkerAndApplicesAfterRepair() {
        raw.delete(counter);
        raw.opsForList().rightPush(counter, "x");
        assertThat(apply(ACTUAL_DELTA)).isEqualTo("counter_wrongtype");
        assertThat(marked()).as("nothing recorded for an unapplied operation").isFalse();
        raw.delete(counter);
        raw.opsForValue().set(counter, Long.toString(RESERVED));
        assertThat(apply(ACTUAL_DELTA)).as("the replay after repair applies").isEqualTo("applied");
        assertThat(counterValue()).isEqualTo(35);
    }

    @Test
    void aWrongTypeMarkerKeyRefusesBeforeWriting() {
        raw.opsForValue().set(applied, "not-a-set");
        assertThat(apply(ACTUAL_DELTA)).isEqualTo("marker_wrongtype");
        assertThat(counterValue()).as("the value was not touched").isEqualTo(RESERVED);
    }

    @Test
    void aNonIntegerCounterOrDeltaRefusesWithoutWriting() {
        raw.opsForValue().set(counter, "12.5");
        assertThat(apply(ACTUAL_DELTA)).isEqualTo("counter_not_integer");
        assertThat(marked()).isFalse();
        raw.opsForValue().set(counter, Long.toString(RESERVED));
        assertThat(apply("abc")).isEqualTo("delta_not_integer");
        assertThat(counterValue()).isEqualTo(RESERVED);
        assertThat(marked()).isFalse();
    }

    @Test
    void anOverflowRefusesWithoutWriting() {
        raw.opsForValue().set(counter, "9223372036854775800");
        assertThat(apply("100")).isEqualTo("overflow");
        assertThat(raw.opsForValue().get(counter)).isEqualTo("9223372036854775800");
        assertThat(marked()).isFalse();
    }

    @Test
    void aMissingCounterIsNeverReadAsExpiredAndHarmless() {
        raw.delete(counter);
        assertThat(apply(ACTUAL_DELTA)).isEqualTo("counter_missing");
        assertThat(raw.hasKey(counter)).as("never re-created from a delta").isFalse();
        assertThat(marked()).isFalse();
    }

    @Test
    void aGenerationMismatchOrMissingEpochAppliesNothingAndDecidesNothing() {
        raw.opsForHash().put(epoch, "generation", "2");
        assertThat(apply(ACTUAL_DELTA)).as("the script reports; retirement is the recovery's decision, never the script's")
                .isEqualTo("generation_mismatch");
        assertThat(counterValue()).isEqualTo(RESERVED);
        assertThat(marked()).isFalse();
        raw.delete(epoch);
        assertThat(apply(ACTUAL_DELTA)).isEqualTo("epoch_missing");
        assertThat(counterValue()).isEqualTo(RESERVED);
    }

    @Test
    void anAclDenialOfEitherWriteLeavesTheCounterAndTheMarkerExactlyAsBefore() {
        // A user allowed INCRBY but not SADD: the apply succeeds, the marker fails, the script undoes the apply
        // before returning - the counter is exactly as before and nothing is recorded. A user denied INCRBY: the
        // apply fails first and nothing is written at all.
        try (RedisClient client = RedisClient.create(uri(null, null));
             StatefulRedisConnection<String, String> admin = client.connect()) {
            RedisCommands<String, String> cmd = admin.sync();
            cmd.aclSetuser("nosadd", io.lettuce.core.AclSetuserArgs.Builder.on().addPassword("pw").allKeys().allCommands()
                    .removeCommand(io.lettuce.core.protocol.CommandType.SADD));
            cmd.aclSetuser("noincr", io.lettuce.core.AclSetuserArgs.Builder.on().addPassword("pw").allKeys().allCommands()
                    .removeCommand(io.lettuce.core.protocol.CommandType.INCRBY));
        }
        assertThat(evalAs("nosadd")).startsWith("marker_failed:");
        assertThat(counterValue()).as("compensated: the estimate stands").isEqualTo(RESERVED);
        assertThat(marked()).isFalse();
        assertThat(evalAs("noincr")).startsWith("apply_failed:");
        assertThat(counterValue()).isEqualTo(RESERVED);
        assertThat(marked()).isFalse();
        assertThat(apply(ACTUAL_DELTA)).as("the replay under the normal user applies once").isEqualTo("applied");
        assertThat(counterValue()).isEqualTo(35);
    }

    private String evalAs(String user) {
        try (RedisClient restricted = RedisClient.create(uri(user, "pw"));
             StatefulRedisConnection<String, String> conn = restricted.connect()) {
            Object result = conn.sync().eval(scriptBody("lua/reconcile_delta_prototype.lua"),
                    io.lettuce.core.ScriptOutputType.VALUE, new String[] {counter, applied, epoch}, opId, ACTUAL_DELTA, "1", "3600000");
            return String.valueOf(result);
        }
    }

    @Test
    void twoCapsWithOneFailingCompleteTheOtherAndReplayFinishesOnlyTheFailedOne() {
        // Multi-cap partial completion: one operation per (reservation, counter); the org counter is WRONGTYPE at
        // the first pass. The key counter applies and is marked; the org counter refuses unmarked. The replay of
        // the whole set applies the org counter once and finds the key counter a duplicate: each exactly once.
        String orgCounter = "{" + tag + "}:limitrule:" + UUID.randomUUID() + ":org=o:2026-09";
        String orgApplied = orgCounter + ":applied";
        String orgOp = opId.replace(":cost", ":org:cost");
        raw.opsForList().rightPush(orgCounter, "x");
        assertThat(apply(ACTUAL_DELTA)).isEqualTo("applied");
        assertThat(raw.execute(prototype, List.of(orgCounter, orgApplied, epoch), orgOp, ACTUAL_DELTA, "1", "3600000")).isEqualTo("counter_wrongtype");
        raw.delete(orgCounter);
        raw.opsForValue().set(orgCounter, Long.toString(RESERVED));
        // replay of the whole operation set
        assertThat(apply(ACTUAL_DELTA)).isEqualTo("duplicate");
        assertThat(raw.execute(prototype, List.of(orgCounter, orgApplied, epoch), orgOp, ACTUAL_DELTA, "1", "3600000")).isEqualTo("applied");
        assertThat(counterValue()).isEqualTo(35);
        assertThat(Long.parseLong(raw.opsForValue().get(orgCounter))).isEqualTo(35);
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
