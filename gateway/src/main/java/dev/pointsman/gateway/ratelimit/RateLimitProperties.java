package dev.pointsman.gateway.ratelimit;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * Rate-limit configuration targets (bound from {@code pointsman.ratelimit.*}). Global caps are
 * gateway-wide and shared across organizations. Null or non-positive means no global ceiling.
 * RPM/TPM/spend are synthesized once by {@link PlatformCeilingRules}: later property rebinding
 * does not change those loaded rules. Their actual windows come from {@code PlatformCeiling};
 * global concurrency is separate and reads this mutable holder at admission. Scoped constraints
 * apply in addition. Defaults are for dev; production overrides in {@code application.yml}.
 */
@Component
@ConfigurationProperties(prefix = "pointsman.ratelimit")
public class RateLimitProperties {

    /** Default strategy name for the rate metrics (RPM/TPM). Budget always uses fixed-window (cumulative). */
    private String strategy = "token-bucket";

    private long rpmWindowMillis = 60_000;          // 1 min
    private long tpmWindowMillis = 60_000;          // 1 min
    private long budgetWindowMillis = 86_400_000;   // 1 day (the spend reset window)

    /** THE PLATFORM BOUND on a throttle hold, order of seconds. The wait itself is never
     *  configured - it is derived from the throttled counter's own refill - this only caps how
     *  long the gateway will hold a request before refusing with the derived wait as the hint. */
    private long throttleMaxHoldMillis = 5_000;

    /** CAP on how long a model-rule refusal is remembered for pre-strategy narrowing. The TTL
     *  itself is the refusal's own derived time-to-room; this bounds the staleness window if an
     *  operator edits or deletes the rule mid-window (the memory is advisory - a capped entry
     *  costs at most one probing pick per cap period, never a wrong refusal). */
    private long refusalMemoryCapMillis = 60_000;

    /** TTL for remembering a BLOCK refusal, which derives no time-to-room of its own (the
     *  reserve script's 't' gate is the throttle's). Mirrors the 429 cooldown's default. */
    private long refusalMemoryBlockTtlMillis = 5_000;

    private Long globalRpm;            // null = no global cap
    private Long globalTpm;
    private Long globalBudgetMicros;
    private Long globalConcurrency;

    public String getStrategy() {
        return strategy;
    }

    public void setStrategy(String strategy) {
        this.strategy = strategy;
    }

    public long getRpmWindowMillis() {
        return rpmWindowMillis;
    }

    public void setRpmWindowMillis(long rpmWindowMillis) {
        this.rpmWindowMillis = rpmWindowMillis;
    }

    public long getTpmWindowMillis() {
        return tpmWindowMillis;
    }

    public void setTpmWindowMillis(long tpmWindowMillis) {
        this.tpmWindowMillis = tpmWindowMillis;
    }

    public long getBudgetWindowMillis() {
        return budgetWindowMillis;
    }

    public void setBudgetWindowMillis(long budgetWindowMillis) {
        this.budgetWindowMillis = budgetWindowMillis;
    }

    public long getThrottleMaxHoldMillis() {
        return throttleMaxHoldMillis;
    }

    public void setThrottleMaxHoldMillis(long throttleMaxHoldMillis) {
        this.throttleMaxHoldMillis = throttleMaxHoldMillis;
    }

    public long getRefusalMemoryCapMillis() {
        return refusalMemoryCapMillis;
    }

    public void setRefusalMemoryCapMillis(long refusalMemoryCapMillis) {
        this.refusalMemoryCapMillis = refusalMemoryCapMillis;
    }

    public long getRefusalMemoryBlockTtlMillis() {
        return refusalMemoryBlockTtlMillis;
    }

    public void setRefusalMemoryBlockTtlMillis(long refusalMemoryBlockTtlMillis) {
        this.refusalMemoryBlockTtlMillis = refusalMemoryBlockTtlMillis;
    }

    public Long getGlobalRpm() {
        return globalRpm;
    }

    public void setGlobalRpm(Long globalRpm) {
        this.globalRpm = globalRpm;
    }

    public Long getGlobalTpm() {
        return globalTpm;
    }

    public void setGlobalTpm(Long globalTpm) {
        this.globalTpm = globalTpm;
    }

    public Long getGlobalBudgetMicros() {
        return globalBudgetMicros;
    }

    public void setGlobalBudgetMicros(Long globalBudgetMicros) {
        this.globalBudgetMicros = globalBudgetMicros;
    }

    public Long getGlobalConcurrency() {
        return globalConcurrency;
    }

    public void setGlobalConcurrency(Long globalConcurrency) {
        this.globalConcurrency = globalConcurrency;
    }
}
