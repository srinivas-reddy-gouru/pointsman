package dev.pointsman.gateway.quality;

import dev.pointsman.gateway.quality.audit.QualityAuditJob;
import dev.pointsman.gateway.quality.audit.QualityAuditJobRepository;
import dev.pointsman.gateway.quality.audit.QualityAuditService;
import dev.pointsman.gateway.quality.judge.EvidencePayload;
import dev.pointsman.gateway.quality.judge.JudgeVerdictParser;
import dev.pointsman.gateway.quality.judge.QualityJudgeService;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.Mockito;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.MapConfigurationPropertySource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.TransactionCallback;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Instant;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.random.RandomGenerator;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyDouble;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * The audit lane's bounds and accounting (AQ24, AQ36): selection is a non-blocking draw, a full queue drops and
 * counts, a judge failure or timeout leaves the job FAILED with no label, and a judge verdict is recorded only as
 * PROXY evidence.
 */
class QualityAuditServiceTest {

    final QualityAuditJobRepository jobs = Mockito.mock(QualityAuditJobRepository.class);
    final JdbcTemplate jdbc = Mockito.mock(JdbcTemplate.class);
    final TransactionTemplate tx = Mockito.mock(TransactionTemplate.class);
    final QualityEvidenceService evidence = Mockito.mock(QualityEvidenceService.class);
    final QualityJudgeService judge = Mockito.mock(QualityJudgeService.class);

    QualityAuditJobRepositoryStub store = new QualityAuditJobRepositoryStub();

    /** Minimal in-memory behaviour for save/findById so state transitions are observable. */
    final class QualityAuditJobRepositoryStub {
        final Map<UUID, QualityAuditJob> rows = new java.util.concurrent.ConcurrentHashMap<>();

        void wire() {
            when(jobs.save(any())).thenAnswer(inv -> {
                QualityAuditJob j = inv.getArgument(0);
                rows.put(j.getId(), j);
                return j;
            });
            when(jobs.findById(any())).thenAnswer(inv -> Optional.ofNullable(rows.get(inv.<UUID>getArgument(0))));
        }
    }

    @SuppressWarnings("unchecked")
    QualityAuditService service(int queueSize, double rate, boolean judgeActive) {
        store.wire();
        when(tx.execute(any())).thenAnswer(inv -> ((TransactionCallback<Object>) inv.getArgument(0)).doInTransaction(Mockito.mock(TransactionStatus.class)));
        Mockito.doAnswer(inv -> {
            ((Consumer<TransactionStatus>) inv.getArgument(0)).accept(Mockito.mock(TransactionStatus.class));
            return null;
        }).when(tx).executeWithoutResult(any());
        when(judge.active()).thenReturn(judgeActive);
        QualityProperties props = new Binder(new MapConfigurationPropertySource(Map.of(
                "pointsman.quality.audit.enabled", "true",
                "pointsman.quality.audit.sample-rate", String.valueOf(rate),
                "pointsman.quality.audit.queue-size", String.valueOf(queueSize),
                "pointsman.quality.audit.retry-attempts", "1",
                "pointsman.quality.judge.provider", "jp",
                "pointsman.quality.judge.model", "jm")))
                .bindOrCreate("pointsman.quality", QualityProperties.class);
        return new QualityAuditService(props, jobs, jdbc, tx, judge, evidence, new SimpleMeterRegistry(), Instant::now,
                () -> RandomGenerator.of("L64X128MixRandom"));
    }

    static QualityAuditService.Ticket ticket(EvidencePayload payload) {
        return new QualityAuditService.Ticket(UUID.randomUUID(), UUID.randomUUID(), "d-" + UUID.randomUUID(), "p", 1L,
                "served-model", 0.0, Instant.now(), "fields", "3", "sk", payload, "rd", "pl");
    }

    static EvidencePayload payload() {
        return new EvidencePayload("d", "served-model", "fields", "3", "q", "a", null, false);
    }

    @Test
    void aq36_aFullQueueDropsAndCountsWithoutEverBlockingTheRequest() {
        QualityAuditService s = service(2, 1.0, false);            // workers not started: nothing drains
        long t0 = System.nanoTime();
        int selected = 0;
        for (int i = 0; i < 1000; i++) {
            if (s.select(() -> ticket(null)).isPresent()) selected++;
        }
        long micros = (System.nanoTime() - t0) / 1000;
        assertThat(selected).isEqualTo(2);
        assertThat(s.queued()).isEqualTo(2);
        assertThat(s.droppedSinceStart()).isEqualTo(998);
        assertThat(micros).isLessThan(500_000);                    // 1000 draws well under half a second: no waiting
    }

    @Test
    void theSampleRateIsTheProbabilityOfSelectionAndTheLaneStatesIt() {
        QualityAuditService s = service(10_000, 0.1, false);
        int selected = 0;
        for (int i = 0; i < 5000; i++) {
            Optional<Double> p = s.select(() -> ticket(null));
            if (p.isPresent()) {
                selected++;
                assertThat(p.get()).isEqualTo(0.1);
            }
        }
        assertThat(selected / 5000.0).isBetween(0.08, 0.12);
    }

    @Test
    void withoutAJudgeTheSelectionAwaitsTheApplicationsValidator() {
        QualityAuditService s = service(10, 1.0, false);
        QualityAuditService.Ticket t = ticket(payload());
        s.process(t);
        assertThat(store.rows.get(t.jobId()).getStatus()).isEqualTo(QualityAuditJob.Status.SELECTED);
        assertThat(store.rows.get(t.jobId()).getReason()).isEqualTo("awaiting_validator");
        verify(judge, never()).assess(any());
    }

    @Test
    void aq24_aJudgeTimeoutLeavesTheJobFailedWithNoLabelAfterTheRetryBound() {
        QualityAuditService s = service(10, 1.0, true);
        when(judge.assess(any())).thenReturn(QualityJudgeService.Outcome.of(QualityJudgeService.Status.TIMED_OUT, "deadline"));
        QualityAuditService.Ticket t = ticket(payload());
        s.process(t);
        assertThat(store.rows.get(t.jobId()).getStatus()).isEqualTo(QualityAuditJob.Status.FAILED);
        verify(judge, Mockito.times(2)).assess(any());            // first try + one retry, never more
        verify(evidence, never()).recordJudgeProxy(any(), any(), any(), any(), any(), any(), any(), any(), any(),
                Mockito.anyBoolean(), any(), anyDouble(), any());
    }

    @Test
    void aJudgeVerdictIsRecordedOnlyAsProxyEvidence() {
        QualityAuditService s = service(10, 1.0, true);
        when(judge.assess(any())).thenReturn(new QualityJudgeService.Outcome(QualityJudgeService.Status.COMPLETED,
                new JudgeVerdictParser.Verdict(QualityOutcome.FAILURE, true), null));
        QualityAuditService.Ticket t = ticket(payload());
        s.process(t);
        assertThat(store.rows.get(t.jobId()).getStatus()).isEqualTo(QualityAuditJob.Status.COMPLETED);
        ArgumentCaptor<String> identity = ArgumentCaptor.forClass(String.class);
        verify(evidence).recordJudgeProxy(eq(t.orgId()), eq(t.decisionId()), eq("served-model"), eq("p"), eq(1L), eq("sk"),
                eq("fields"), eq("3"), eq(QualityOutcome.FAILURE), eq(true), eq(t.jobId().toString()), anyDouble(),
                identity.capture());
        assertThat(identity.getValue()).isEqualTo("jp/jm");
    }

    @Test
    void anAbstentionOrMalformedAnswerIsUngradedNotAFailure() {
        QualityAuditService s = service(10, 1.0, true);
        when(judge.assess(any())).thenReturn(QualityJudgeService.Outcome.of(QualityJudgeService.Status.MALFORMED, "x"));
        QualityAuditService.Ticket t = ticket(payload());
        s.process(t);
        assertThat(store.rows.get(t.jobId()).getStatus()).isEqualTo(QualityAuditJob.Status.UNGRADED);
    }

    @Test
    void theDropTallyIsWrittenPerProfileHourOnFlush() {
        QualityAuditService s = service(1, 1.0, false);
        for (int i = 0; i < 5; i++) s.select(() -> ticket(null));
        s.flushDrops();   // the mocked UPDATE matches no row (0), so the tally row is INSERTED
        verify(jdbc).update(eq("INSERT INTO quality_audit_drops (profile_id, hour_start, dropped) VALUES (?, ?, ?)"),
                eq("p"), any(), eq(4L));
    }
}
