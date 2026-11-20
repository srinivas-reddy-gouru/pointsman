package dev.pointsman.gateway.quality;

import dev.pointsman.gateway.quality.audit.QualityAuditJob;
import dev.pointsman.gateway.quality.audit.QualityAuditJobRepository;
import dev.pointsman.gateway.quality.audit.QualityAuditService;
import dev.pointsman.gateway.quality.judge.QualityJudgeService;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.Mockito;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.MapConfigurationPropertySource;
import org.springframework.data.jpa.repository.Query;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.TransactionCallback;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Duration;
import java.time.Instant;
import java.util.Collection;
import java.util.Map;
import java.util.random.RandomGenerator;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * The audit lane's declared retention (AQ56 file/retention, R5 of the release-candidate acceptance matrix): the daily
 * purge removes only FINISHED jobs older than pointsman.quality.audit.retention-days, measured on the service's own
 * clock, and never a SELECTED or ADMITTED job. Pins the service's arguments and the repository's predicate. The JPQL
 * itself is executed on real Postgres by RetentionServiceTest#auditPurgeRemovesOnlyFinishedJobsStrictlyOlderThanTheWindow,
 * inside that class's existing context.
 */
class QualityAuditRetentionTest {
    static final Instant NOW = Instant.parse("2026-10-06T12:00:00Z");

    @SuppressWarnings("unchecked")
    QualityAuditService service(QualityAuditJobRepository jobs, int retentionDays) {
        TransactionTemplate tx = Mockito.mock(TransactionTemplate.class);
        when(tx.execute(any())).thenAnswer(inv -> ((TransactionCallback<Object>) inv.getArgument(0))
                .doInTransaction(Mockito.mock(TransactionStatus.class)));
        QualityProperties props = new Binder(new MapConfigurationPropertySource(Map.of(
                "pointsman.quality.audit.enabled", "true",
                "pointsman.quality.audit.retention-days", String.valueOf(retentionDays),
                "pointsman.quality.judge.provider", "jp",
                "pointsman.quality.judge.model", "jm")))
                .bindOrCreate("pointsman.quality", QualityProperties.class);
        return new QualityAuditService(props, jobs, Mockito.mock(JdbcTemplate.class), tx,
                Mockito.mock(QualityJudgeService.class), Mockito.mock(QualityEvidenceService.class),
                new SimpleMeterRegistry(), () -> NOW, () -> RandomGenerator.of("L64X128MixRandom"));
    }

    @Test
    @SuppressWarnings("unchecked")
    void purgeRemovesOnlyFinishedJobsOlderThanTheRetentionWindowOnTheServiceClock() {
        QualityAuditJobRepository jobs = Mockito.mock(QualityAuditJobRepository.class);
        when(jobs.purge(any(), any())).thenReturn(7);
        assertThat(service(jobs, 30).purge()).isEqualTo(7);
        ArgumentCaptor<Collection<QualityAuditJob.Status>> statuses = ArgumentCaptor.forClass(Collection.class);
        ArgumentCaptor<Instant> cutoff = ArgumentCaptor.forClass(Instant.class);
        verify(jobs).purge(statuses.capture(), cutoff.capture());
        assertThat(statuses.getValue()).containsExactlyInAnyOrder(QualityAuditJob.Status.COMPLETED,
                QualityAuditJob.Status.UNGRADED, QualityAuditJob.Status.FAILED, QualityAuditJob.Status.EXPIRED);
        assertThat(statuses.getValue()).doesNotContain(QualityAuditJob.Status.SELECTED, QualityAuditJob.Status.ADMITTED);
        assertThat(cutoff.getValue()).isEqualTo(NOW.minus(Duration.ofDays(30)));
    }

    @Test
    void theWindowFollowsTheConfiguredRetentionDays() {
        QualityAuditJobRepository jobs = Mockito.mock(QualityAuditJobRepository.class);
        service(jobs, 1).purge();
        verify(jobs).purge(any(), Mockito.eq(NOW.minus(Duration.ofDays(1))));
    }

    @Test
    void theRepositoryDeletesStrictlyOlderRowsInTheGivenStatusesOnly() throws Exception {
        String jpql = QualityAuditJobRepository.class.getMethod("purge", Collection.class, Instant.class)
                .getAnnotation(Query.class).value();
        assertThat(jpql.replaceAll("\\s+", " "))
                .isEqualTo("delete from QualityAuditJob j where j.updatedAt < :before and j.status in :finished");
    }
}
