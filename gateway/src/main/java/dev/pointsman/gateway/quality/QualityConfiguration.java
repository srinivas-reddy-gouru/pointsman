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

        /** THE served-pipeline computation (review 07, R4/R5): promotion, serving and audit capture share it. */
        @Bean
        dev.pointsman.gateway.quality.policy.QualityPipelines qualityPipelines(QualityProperties props) {
            return dev.pointsman.gateway.quality.policy.QualityPipelines.from(props);
        }

        @Bean
        QualityGuardedStrategy qualityGuardedStrategy(QualityPolicySnapshot snapshot, ModelRegistry registry,
                                                      QualityLabelCountsJob counts, MeterRegistry meters,
                                                      ObjectProvider<dev.pointsman.gateway.routing.jev.JevProperties> jevProps,
                                                      ObjectProvider<dev.pointsman.gateway.routing.jev.JevClassifier> jev,
                                                      dev.pointsman.gateway.quality.policy.QualityPipelines pipelines,
                                                      dev.pointsman.gateway.quality.routing.QualityServeDisclosure disclosure) {
            QualityGuardedStrategy strategy = new QualityGuardedStrategy(snapshot, registry, counts, meters, Instant::now,
                    ThreadLocalRandom::current);
            strategy.setPipelines(pipelines);
            // the audit lane records the serving profile's pipeline with every selection (R5)
            disclosure.setPipelineOf((group, profileId) -> snapshot.current()
                    .map(l -> l.byGroup().getOrDefault(group, java.util.List.of()).stream()
                            .filter(p -> p.id().equals(profileId)).findFirst().map(pipelines::of).orElse(null))
                    .orElse(null));
            // Jev is a task SOURCE for profiles that declare it, with Jev's own opt-ins and bounds; absent, those
            // profiles fall back to the group default with reason jev_unavailable.
            if (jevProps.getIfAvailable() != null && jev.getIfAvailable() != null) {
                strategy.setJev(jevProps.getIfAvailable(), jev.getIfAvailable());
            }
            return strategy;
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
            service.setPipelines(dev.pointsman.gateway.quality.policy.QualityPipelines.from(props));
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

        @Bean
        dev.pointsman.gateway.quality.auxiliary.QualityAuxLedger qualityAuxLedger(
                org.springframework.jdbc.core.JdbcTemplate jdbc, TransactionTemplate tx, QualityProperties props,
                MeterRegistry meters) {
            var ledger = new dev.pointsman.gateway.quality.auxiliary.QualityAuxLedger(jdbc, tx, props, meters, Instant::now);
            try {
                ledger.ensureAccount();
            } catch (RuntimeException e) {
                // the account row is created on the first successful boot; until then reservations are refused
                org.slf4j.LoggerFactory.getLogger(QualityConfiguration.class)
                        .warn("[quality] auxiliary account not initialised yet: {}", e.toString());
            }
            return ledger;
        }

        @Bean(destroyMethod = "shutdownNow")
        java.util.concurrent.ExecutorService qualityJudgeExecutor() {
            return java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor();
        }

        /** Present only when the operator enabled the judge; the audit lane then hands it content (with consent). */
        @Bean
        @ConditionalOnProperty(prefix = "pointsman.quality.judge", name = "enabled", havingValue = "true")
        dev.pointsman.gateway.quality.judge.QualityJudgeService qualityJudgeService(
                QualityProperties props, dev.pointsman.gateway.quality.auxiliary.QualityAuxLedger ledger,
                java.util.List<dev.pointsman.gateway.routing.LlmProvider> providers,
                ObjectProvider<dev.pointsman.gateway.routing.DynamicProviderSource> dynamic,
                java.util.function.BiFunction<String, dev.pointsman.gateway.api.dto.ChatCompletionResponse, java.math.BigDecimal> qualityAuxPrice,
                java.util.concurrent.ExecutorService qualityJudgeExecutor, MeterRegistry meters, ModelRegistry registry) {
            java.util.function.Function<String, java.util.Optional<dev.pointsman.gateway.routing.LlmProvider>> byName =
                    name -> providers.stream().filter(p -> p.name().equals(name)).findFirst()
                            .or(() -> java.util.Optional.ofNullable(dynamic.getIfAvailable()).flatMap(d -> d.forName(name)));
            dev.pointsman.gateway.quality.judge.QualityJudgeService.CostOf cost =
                    response -> qualityAuxPrice.apply(props.judge().model(), response);
            var service = new dev.pointsman.gateway.quality.judge.QualityJudgeService(props, ledger, byName,
                    qualityJudgeExecutor, cost, meters);
            service.setRegistry(registry::snapshot);
            return service;
        }

        @Bean(initMethod = "start", destroyMethod = "stop")
        dev.pointsman.gateway.quality.audit.QualityAuditService qualityAuditService(
                QualityProperties props, dev.pointsman.gateway.quality.audit.QualityAuditJobRepository jobs,
                org.springframework.jdbc.core.JdbcTemplate jdbc, TransactionTemplate tx,
                ObjectProvider<dev.pointsman.gateway.quality.judge.QualityJudgeService> judge,
                QualityEvidenceService evidence, MeterRegistry meters) {
            return new dev.pointsman.gateway.quality.audit.QualityAuditService(props, jobs, jdbc, tx,
                    judge.getIfAvailable(), evidence, meters, Instant::now, ThreadLocalRandom::current);
        }

        /** Observed cost of one auxiliary call in micro-USD; null when usage was not observed or the model is unpriced
         *  (never zero for an unknown). */
        @Bean
        java.util.function.BiFunction<String, dev.pointsman.gateway.api.dto.ChatCompletionResponse, java.math.BigDecimal>
                qualityAuxPrice(ModelRegistry registry) {
            return (model, response) -> {
                if (response == null || response.usage() == null || Boolean.TRUE.equals(response.usage().estimated())
                        || !registry.snapshot().isPriced(model)) {
                    return null;
                }
                java.math.BigDecimal usd = dev.pointsman.gateway.tenancy.UsageCosts.cost(registry.snapshot(), model,
                        response.usage(), null);
                return usd == null ? null : usd.movePointRight(6).setScale(0, java.math.RoundingMode.CEILING);
            };
        }

        @Bean
        @ConditionalOnProperty(prefix = "pointsman.quality.observation", name = "alternative-answers", havingValue = "true")
        dev.pointsman.gateway.quality.observation.AlternativeAnswerCollector qualityAlternativeAnswers(
                QualityProperties props, dev.pointsman.gateway.quality.auxiliary.QualityAuxLedger ledger,
                java.util.List<dev.pointsman.gateway.routing.LlmProvider> providers,
                ObjectProvider<dev.pointsman.gateway.routing.DynamicProviderSource> dynamic,
                java.util.concurrent.ExecutorService qualityJudgeExecutor,
                java.util.function.BiFunction<String, dev.pointsman.gateway.api.dto.ChatCompletionResponse, java.math.BigDecimal> qualityAuxPrice,
                MeterRegistry meters, ModelRegistry registry) {
            java.util.function.Function<String, java.util.Optional<dev.pointsman.gateway.routing.LlmProvider>> byName =
                    name -> providers.stream().filter(p -> p.name().equals(name)).findFirst()
                            .or(() -> java.util.Optional.ofNullable(dynamic.getIfAvailable()).flatMap(d -> d.forName(name)));
            var collector = new dev.pointsman.gateway.quality.observation.AlternativeAnswerCollector(props, ledger, byName,
                    qualityJudgeExecutor, qualityAuxPrice, meters, ThreadLocalRandom::current, Instant::now);
            collector.setRegistry(registry::snapshot);
            return collector;
        }

        @Bean
        @ConditionalOnProperty(prefix = "pointsman.quality.observation", name = "decision-only", havingValue = "true")
        dev.pointsman.gateway.quality.observation.QualityDecisionObserver qualityDecisionObserver(
                QualityPolicySnapshot snapshot, QualityGuardedStrategy strategy, MeterRegistry meters,
                ObjectProvider<dev.pointsman.gateway.quality.observation.AlternativeAnswerCollector> alternatives) {
            return new dev.pointsman.gateway.quality.observation.QualityDecisionObserver(snapshot, strategy, meters,
                    alternatives.getIfAvailable());
        }

        /** The bounded cascade (S7): present only when the operator enabled it; startup refuses a bad verifier. */
        @Bean
        @ConditionalOnProperty(prefix = "pointsman.quality.cascade", name = "enabled", havingValue = "true")
        dev.pointsman.gateway.quality.cascade.QualityCascade qualityCascade(
                QualityProperties props, dev.pointsman.gateway.quality.auxiliary.QualityAuxLedger ledger,
                java.util.List<dev.pointsman.gateway.routing.LlmProvider> providers,
                ObjectProvider<dev.pointsman.gateway.routing.DynamicProviderSource> dynamic, ModelRegistry registry,
                dev.pointsman.gateway.routing.FallbackLadder ladder,
                java.util.concurrent.ExecutorService qualityJudgeExecutor,
                java.util.function.BiFunction<String, dev.pointsman.gateway.api.dto.ChatCompletionResponse, java.math.BigDecimal> qualityAuxPrice,
                ObjectProvider<dev.pointsman.gateway.config.RoutingProperties> routing,
                MeterRegistry meters) {
            dev.pointsman.gateway.config.RoutingProperties rp = routing.getIfAvailable();
            dev.pointsman.gateway.quality.cascade.QualityCascade.requireQualityGroups(props.cascade().groups(), g -> {
                var group = rp == null || rp.groups() == null ? null : rp.groups().get(g);
                return group == null ? null
                        : dev.pointsman.gateway.routing.strategy.RoutingStrategies.canonical(group.strategy());
            });
            java.util.function.Function<String, java.util.Optional<dev.pointsman.gateway.routing.LlmProvider>> byName =
                    name -> providers.stream().filter(p -> p.name().equals(name)).findFirst()
                            .or(() -> java.util.Optional.ofNullable(dynamic.getIfAvailable()).flatMap(d -> d.forName(name)));
            return new dev.pointsman.gateway.quality.cascade.QualityCascade(props, ledger, byName, registry::snapshot,
                    ladder::destinationViolation, qualityJudgeExecutor, qualityAuxPrice, meters);
        }

        @Bean
        QualityHousekeeping qualityHousekeeping(dev.pointsman.gateway.quality.audit.QualityAuditService audit,
                                                dev.pointsman.gateway.quality.auxiliary.QualityAuxLedger ledger) {
            return new QualityHousekeeping(audit, ledger);
        }
    }

    /** Minute-interval housekeeping: drop tallies, expired selections and stale auxiliary reservations; daily purge. */
    public static class QualityHousekeeping {
        private final dev.pointsman.gateway.quality.audit.QualityAuditService audit;
        private final dev.pointsman.gateway.quality.auxiliary.QualityAuxLedger ledger;

        QualityHousekeeping(dev.pointsman.gateway.quality.audit.QualityAuditService audit,
                            dev.pointsman.gateway.quality.auxiliary.QualityAuxLedger ledger) {
            this.audit = audit;
            this.ledger = ledger;
        }

        @Scheduled(fixedDelay = 60_000, initialDelay = 60_000)
        public void minute() {
            audit.flushDrops();
            audit.expire();
            ledger.expireStale();
        }

        @Scheduled(fixedDelay = 86_400_000, initialDelay = 3_600_000)
        public void daily() {
            audit.purge();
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
