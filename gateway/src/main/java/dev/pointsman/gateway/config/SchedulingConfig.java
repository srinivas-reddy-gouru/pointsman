package dev.pointsman.gateway.config;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;

/**
 * THE SCHEDULER FOR THE GATEWAY'S {@code @Scheduled} JOBS (review of the 15 September stores smoke). With virtual threads
 * on, Boot configures a {@code SimpleAsyncTaskScheduler}, and "scheduling with a fixed delay enforces execution on a
 * single scheduler thread" (Spring 6.2 javadoc). Every fixed-delay job here - the cache write admission, the budget store
 * checks, both reconcilers, the bandit parameter poll, the budget rollup - shared that one thread, so one slow job delayed
 * all the others, including the checks that decide admission. A small pool lets them run side by side. Each job bounds
 * its own I/O with its own timeouts, so the pool is sized for isolation, not throughput. Journal replay, which runs for
 * as long as there is a backlog, does not use this scheduler at all: {@code UsageJournal} owns its replay thread.
 */
@Configuration
public class SchedulingConfig {

    @Bean(destroyMethod = "shutdown")
    ThreadPoolTaskScheduler taskScheduler(@Value("${pointsman.scheduling.pool-size:4}") int poolSize) {
        return scheduler(poolSize);
    }

    static ThreadPoolTaskScheduler scheduler(int poolSize) {
        if (poolSize < 2) {
            throw new IllegalArgumentException(
                    "pointsman.scheduling.pool-size must be at least 2: one slow scheduled job must not stop the others");
        }
        ThreadPoolTaskScheduler scheduler = new ThreadPoolTaskScheduler();
        scheduler.setPoolSize(poolSize);
        scheduler.setThreadNamePrefix("pointsman-scheduling-");
        return scheduler;
    }
}
