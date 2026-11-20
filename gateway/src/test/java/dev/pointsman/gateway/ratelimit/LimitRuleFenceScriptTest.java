package dev.pointsman.gateway.ratelimit;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.script.RedisScript;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The budget fence inside the scripts (budget recovery design 4.1), against real Redis. Each untrusted condition
 * returns FENCED and writes nothing; a trusted call behaves exactly as the unfenced script did; a missing counter is
 * never read as zero. Driven through the scripts directly so each condition is set up exactly, without the engine.
 */
class LimitRuleFenceScriptTest extends AbstractRedisStrategyTest {

    private static final long NOW = 1_700_000_000_000L;
    private static final long TTL = 86_400_000L;

    private String tag;
    private String epoch;
    private String counters;
    private String costKey;
    @SuppressWarnings("rawtypes")
    private RedisScript<List> reserve;
    private RedisScript<Long> cost;

    @BeforeEach
    void setUp() {
        tag = UUID.randomUUID().toString();
        epoch = CounterSlot.tagged(tag, "budget:epoch");
        counters = CounterSlot.tagged(tag, "budget:counters");
        costKey = CounterSlot.tagged(tag, "limitrule:" + UUID.randomUUID() + ":2026-09");
        reserve = executor.listScript("lua/limit_rule_reserve.lua");
        cost = executor.longScript("lua/limit_rule_cost.lua");
    }

    private String liveRunId() {
        String info = raw.execute((org.springframework.data.redis.core.RedisCallback<String>) c ->
                String.valueOf(c.serverCommands().info("server").getProperty("run_id")));
        return info;
    }

    /** A durably activated epoch: what the activation protocol leaves after step A4. */
    private void trust(String generation) {
        raw.opsForHash().put(epoch, "generation", generation);
        raw.opsForHash().put(epoch, "seq", "0");
        raw.opsForHash().put(epoch, "redis_run_id", liveRunId());
        raw.opsForHash().put(epoch, "activation_id", "test-activation");
        raw.opsForHash().put(epoch, "active", "1");
    }

    @Test
    @DisplayName("an epoch whose activation is not durably acknowledged admits nothing -> FENCED(7), nothing written")
    void anInactiveEpochAdmitsNothing() {
        trust("1");
        raw.opsForHash().put(epoch, "active", "0");
        assertThat(reserveCost(100, "1", "1", "z")).containsExactly(-1L, 7L, 1L, 0L);
        assertNothingWritten(0);
        raw.opsForHash().delete(epoch, "active");   // a phase-1 epoch with no flag is not active either
        assertThat(reserveCost(100, "1", "1", "z")).containsExactly(-1L, 7L, 1L, 0L);
        assertNothingWritten(0);
    }

    @Test
    @DisplayName("activation A2 writes an inactive epoch; A4 activates only on a matching generation and id")
    void activationScriptsHonourGenerationAndId() {
        RedisScript<Long> activate = executor.longScript("lua/budget_epoch_activate.lua");
        RedisScript<Long> complete = executor.longScript("lua/budget_epoch_complete.lua");
        assertThat(executor.evalLong(activate, List.of(epoch, counters), "1", "id-a", "1", costKey)).isEqualTo(1L);
        assertThat(raw.opsForHash().get(epoch, "active")).isEqualTo("0");
        assertThat(raw.opsForSet().isMember(counters, costKey)).as("adopted into the set").isTrue();
        assertThat(executor.evalLong(activate, List.of(epoch, counters), "1", "id-b", "2"))
                .as("an unfinished activation of this generation may be taken over").isEqualTo(1L);
        assertThat(executor.evalLong(activate, List.of(epoch, counters), "1", "id-stale", "1"))
                .as("a stale claim never overwrites its successor's inactive epoch").isEqualTo(-1L);
        assertThat(raw.opsForHash().get(epoch, "activation_id")).isEqualTo("id-b");
        assertThat(executor.evalLong(complete, List.of(epoch), "1", "id-a")).as("the superseded id").isZero();
        assertThat(executor.evalLong(complete, List.of(epoch), "2", "id-b")).as("another generation").isZero();
        assertThat(executor.evalLong(complete, List.of(epoch), "1", "id-b")).isEqualTo(1L);
        assertThat(raw.opsForHash().get(epoch, "active")).isEqualTo("1");
        assertThat(executor.evalLong(activate, List.of(epoch, counters), "1", "id-c", "3"))
                .as("an ACTIVE epoch of this generation is never replaced").isZero();
        assertThat(executor.evalLong(activate, List.of(epoch, counters), "2", "id-d", "1"))
                .as("a newer generation replaces it, inactive, with an empty counter set").isEqualTo(1L);
        assertThat(raw.opsForHash().get(epoch, "active")).isEqualTo("0");
        assertThat(raw.hasKey(counters)).isFalse();
        assertThat(executor.evalLong(activate, List.of(epoch, counters), "1", "id-e", "9"))
                .as("an older generation never replaces a newer one").isZero();
        raw.delete(epoch);
        assertThat(executor.evalLong(complete, List.of(epoch), "2", "id-d")).as("missing epoch").isEqualTo(-1L);
    }

    /** One BLOCK cost counter of budget 1000 micros reserving {@code amount}, fenced at {@code generation}. */
    private List<Long> reserveCost(long amount, String gate, String generation, String init) {
        List<String> args = new ArrayList<>(List.of(Long.toString(NOW),
                "cost", "budget", Long.toString(amount), "1000", "0", Long.toString(TTL), gate,
                generation, "0", init));
        return executor.evalLongs(reserve, List.of(costKey, epoch, counters), args.toArray(String[]::new));
    }

    private void assertNothingWritten(long seqBefore) {
        assertThat(raw.opsForValue().get(costKey)).as("counter").isNull();
        Object seq = raw.opsForHash().get(epoch, "seq");
        assertThat(seq == null ? -1 : Long.parseLong((String) seq)).as("seq").isEqualTo(seqBefore);
    }

    @Test
    @DisplayName("a trusted, initialized counter reserves as before and advances seq")
    void aTrustedCounterReserves() {
        trust("1");
        assertThat(reserveCost(100, "1", "1", "0").get(0)).isZero();
        assertThat(reserveCost(100, "1", "1", "-").get(0)).as("member now: no init needed").isZero();
        assertThat(raw.opsForValue().get(costKey)).isEqualTo("200");
        assertThat(raw.opsForHash().get(epoch, "seq")).isEqualTo("2");
        assertThat(raw.opsForSet().isMember(counters, costKey)).isTrue();
    }

    @Test
    @DisplayName("epoch missing -> FENCED(1), nothing written")
    void epochMissingFences() {
        assertThat(reserveCost(100, "1", "1", "0")).containsExactly(-1L, 1L, 1L, 0L);
        assertNothingWritten(-1);
    }

    @Test
    @DisplayName("run_id differs -> FENCED(2), nothing written")
    void runIdFences() {
        trust("1");
        raw.opsForHash().put(epoch, "redis_run_id", "0000000000000000000000000000000000000000");
        assertThat(reserveCost(100, "1", "1", "0")).containsExactly(-1L, 2L, 1L, 0L);
        assertNothingWritten(0);
    }

    @Test
    @DisplayName("generation differs -> FENCED(3), nothing written")
    void generationFences() {
        trust("2");
        assertThat(reserveCost(100, "1", "1", "0")).containsExactly(-1L, 3L, 1L, 0L);
        assertNothingWritten(0);
    }

    @Test
    @DisplayName("THE RE-GRANT: a member counter whose key is gone -> FENCED(4), never read as zero")
    void aLostCounterIsNeverReadAsZero() {
        trust("1");
        assertThat(reserveCost(900, "1", "1", "0").get(0)).isZero();
        raw.delete(costKey);
        assertThat(reserveCost(900, "1", "1", "0")).as("even with an init offered")
                .containsExactly(-1L, 4L, 1L, 0L);
        assertThat(raw.opsForValue().get(costKey)).isNull();
    }

    @Test
    @DisplayName("a non-member counter without an init value -> FENCED(6)")
    void uninitializedFences() {
        trust("1");
        assertThat(reserveCost(100, "1", "1", "-")).containsExactly(-1L, 6L, 1L, 0L);
        assertNothingWritten(0);
    }

    @Test
    @DisplayName("generation 1's implicit zero never overwrites a counter that predates the fence")
    void implicitZeroNeverOverwritesAnUnadoptedCounter() {
        trust("1");
        raw.opsForValue().set(costKey, "950");
        assertThat(reserveCost(100, "1", "1", "z")).containsExactly(-1L, 6L, 1L, 0L);
        assertThat(raw.opsForValue().get(costKey)).isEqualTo("950");
        raw.delete(costKey);
        assertThat(reserveCost(100, "1", "1", "z").get(0)).as("absent: zero is the truth").isZero();
        assertThat(raw.opsForValue().get(costKey)).isEqualTo("100");
    }

    @Test
    @DisplayName("an init value is the balance checked against, not zero")
    void initIsTheBalance() {
        trust("1");
        List<Long> refused = reserveCost(300, "1", "1", "800");
        assertThat(refused.get(0)).as("800 + 300 > 1000 refuses").isEqualTo(1L);
        assertNothingWritten(0);
    }

    @Test
    @DisplayName("a WARN cost counter under a fence is skipped, not refused, and not written")
    void warnIsAdvisoryUnderAFence() {
        List<Long> out = reserveCost(100, "0", "1", "0");
        assertThat(out.get(0)).isZero();
        assertThat(out.subList(7, out.size())).containsExactly(-1L);
        assertThat(raw.opsForValue().get(costKey)).isNull();
    }

    @Test
    @DisplayName("settlement never re-creates a lost counter, and never adjusts across generations")
    void settlementIsFenced() {
        trust("1");
        reserveCost(500, "1", "1", "0");
        assertThat(executor.evalLong(cost, List.of(costKey, epoch, counters), "-100", Long.toString(TTL), "2"))
                .as("other generation").isEqualTo(-1L);
        raw.delete(costKey);
        assertThat(executor.evalLong(cost, List.of(costKey, epoch, counters), "250", Long.toString(TTL), "1"))
                .as("lost counter").isEqualTo(-1L);
        assertThat(raw.opsForValue().get(costKey)).isNull();
    }

    @Test
    @DisplayName("a trusted settlement adjusts, clamps at zero and advances seq")
    void trustedSettlementAdjusts() {
        trust("1");
        reserveCost(500, "1", "1", "0");
        assertThat(executor.evalLong(cost, List.of(costKey, epoch, counters), "-300", Long.toString(TTL), "1"))
                .isEqualTo(200L);
        assertThat(raw.opsForHash().get(epoch, "seq")).isEqualTo("2");
    }

    /** Was part of trustedSettlementAdjusts: -700 on a 500 balance was CLAMPED to 0 silently. A counter holding less
     *  than a delta takes away is missing spend; v1 qualification Q02.14 (24 September 2026) refuses it before any write
     *  (-2) - the engine fences the tag - instead of repairing the number. */
    @Test
    void aSettlementThatWouldGoNegativeIsRefusedAndWritesNothing() {
        trust("1");
        reserveCost(500, "1", "1", "0");
        assertThat(executor.evalLong(cost, List.of(costKey, epoch, counters), "-700", Long.toString(TTL), "1"))
                .isEqualTo(-2L);
        assertThat(raw.opsForValue().get(costKey)).isEqualTo("500");
        assertThat(raw.opsForHash().get(epoch, "seq")).as("nothing written: seq unchanged").isEqualTo("1");
    }
}
