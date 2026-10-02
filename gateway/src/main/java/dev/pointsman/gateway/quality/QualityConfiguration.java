package dev.pointsman.gateway.quality;

import dev.pointsman.gateway.config.RoutingProperties;
import dev.pointsman.gateway.quality.adjudication.QualityEpochRepository;
import dev.pointsman.gateway.quality.adjudication.QualityEpochService;
import dev.pointsman.gateway.quality.policy.QualityPolicyService;
import dev.pointsman.gateway.quality.policy.QualityPolicySnapshot;
import dev.pointsman.gateway.quality.policy.QualityPolicyVersionRepository;
import dev.pointsman.gateway.quality.routing.QualityGuardedStrategy;
import dev.pointsman.gateway.quality.routing.QualityLabelCountsJob;
import dev.pointsman.gateway.registry.ModelRegistry;
import dev.pointsman.gateway.tenancy.AdminAuditor;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Instant;
import java.util.concurrent.ThreadLocalRandom;

/**
 * Quality-guarded routing's beans. {@link QualityProperties} always binds (so a malformed value refuses startup by
 * name even with the feature off); EVERYTHING ELSE exists only with {@code pointsman.quality.enabled=true}. With the
 * flag off there is no strategy bean, no snapshot, no background job and no policy service, and a group that names
 * {@code quality-guarded} refuses startup (see {@code RoutingStrategies.mustNotDegrade}).
 */
@Configuration
@EnableConfigurationProperties(QualityProperties.class)
public class QualityConfiguration {

    /** Bounded read for the exploration-count job, events per refresh. */
    static final int COUNTS_MAX_EVENTS = 200_000;

    @Configuration
    @ConditionalOnProperty(prefix = "pointsman.quality", name = "enabled", havingValue = "true")
    static class Enabled {

        @Bean
        QualityPolicySnapshot qualityPolicySnapshot(QualityPolicyVersionRepository versions, QualityProperties props,
                                                    MeterRegistry meters) {
            QualityPolicySnapshot snapshot = new QualityPolicySnapshot(versions, props, meters);
            snapshot.refresh();
            return snapshot;
        }

        @Bean
        QualityLabelCountsJob qualityLabelCounts(QualityEventRepository events, QualityPolicySnapshot snapshot,
                                                 MeterRegistry meters) {
            return new QualityLabelCountsJob(events, snapshot, meters, COUNTS_MAX_EVENTS);
        }

        @Bean
        QualityGuardedStrategy qualityGuardedStrategy(QualityPolicySnapshot snapshot, ModelRegistry registry,
                                                      QualityLabelCountsJob counts, MeterRegistry meters) {
            return new QualityGuardedStrategy(snapshot, registry, counts, meters, Instant::now,
                    ThreadLocalRandom::current);
        }

        @Bean
        QualityPolicyService qualityPolicyService(QualityPolicyVersionRepository versions, QualityEpochRepository epochs,
                                                  QualityEpochService epochService, ModelRegistry registry,
                                                  ObjectProvider<RoutingProperties> routing,
                                                  QualityPolicySnapshot snapshot, AdminAuditor auditor,
                                                  TransactionTemplate tx, QualityProperties props,
                                                  ObjectProvider<dev.pointsman.gateway.control.ControlPlaneChange> change) {
            QualityPolicyService service = new QualityPolicyService(versions, epochs, epochService, registry,
                    routing::getIfAvailable, snapshot, auditor, tx, props, Instant::now);
            dev.pointsman.gateway.control.ControlPlaneChange c = change.getIfAvailable();
            if (c != null) {
                service.setControlChanged(c::changed);
            }
            return service;
        }

        @Bean
        QualityRefreshJob qualityRefreshJob(QualityPolicySnapshot snapshot, QualityLabelCountsJob counts) {
            return new QualityRefreshJob(snapshot, counts);
        }
    }

    /** The background refresh: policy first, then the counts that depend on it. Never on the request path. */
    public static class QualityRefreshJob {
        private final QualityPolicySnapshot snapshot;
        private final QualityLabelCountsJob counts;

        QualityRefreshJob(QualityPolicySnapshot snapshot, QualityLabelCountsJob counts) {
            this.snapshot = snapshot;
            this.counts = counts;
        }

        @Scheduled(fixedDelayString = "${pointsman.quality.snapshot-refresh-ms:10000}",
                initialDelayString = "${pointsman.quality.snapshot-refresh-ms:10000}")
        public void refresh() {
            snapshot.refresh();
            counts.refresh();   // contains its own store failures; keeps what it holds
        }
    }
}
