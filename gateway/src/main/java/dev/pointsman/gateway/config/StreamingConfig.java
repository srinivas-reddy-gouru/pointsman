package dev.pointsman.gateway.config;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import reactor.core.scheduler.Scheduler;
import reactor.core.scheduler.Schedulers;

/**
 * The timing seam for the streaming path's mid-stream idle timeout (NG-1) — the streaming sibling of
 * {@link ClockConfig}. Production wires the shared {@code Schedulers.parallel()}; a test injects a
 * {@code VirtualTimeScheduler} and advances it, so "the stream went quiet for N ms" is a controllable step,
 * not a wall-clock wait. That controllability is the whole point: a TIME-axis behaviour tested by advancing
 * a scheduler, never by {@code Thread.sleep}.
 *
 * <p><b>{@code destroyMethod = ""}</b> keeps Spring from disposing the SHARED, process-wide parallel
 * scheduler on context shutdown — this bean references it, it does not own it.
 */
@Configuration
public class StreamingConfig {

    @Bean(destroyMethod = "")
    public Scheduler streamTimeoutScheduler() {
        return Schedulers.parallel();
    }
}
