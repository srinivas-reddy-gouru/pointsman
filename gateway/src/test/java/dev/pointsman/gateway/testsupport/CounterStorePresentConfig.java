package dev.pointsman.gateway.testsupport;

import dev.pointsman.gateway.identity.LimitWriteGuard;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;

/**
 * Declares "an enforcer exists in this context" for tests that exercise limit-WRITE semantics
 * (door refusals, clamps, folding, effective reads) on the H2 fast profile, where the counter
 * store is off. Without this, {@link LimitWriteGuard} would refuse the very writes those tests
 * exist to assert - correctly for a deployment, wrongly for a test whose subject is the door,
 * not the store. The guard's own refusal is pinned with the REAL guard in
 * {@code LimitWriteRefusalApiTest}; this bypass is never imported there.
 */
@TestConfiguration
public class CounterStorePresentConfig {

    @Bean
    @Primary
    LimitWriteGuard enforcerPresentGuard() {
        return LimitWriteGuard.enforcerPresent();
    }
}
