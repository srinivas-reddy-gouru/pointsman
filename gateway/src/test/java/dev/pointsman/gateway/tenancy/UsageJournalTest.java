package dev.pointsman.gateway.tenancy;

import dev.pointsman.gateway.identity.TestBundles;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class UsageJournalTest {
    @TempDir Path directory;
    private final UsageEventRepository repo = mock(UsageEventRepository.class);
    private final SimpleMeterRegistry meters = new SimpleMeterRegistry();

    private UsageJournal open(int limit) throws Exception { return new UsageJournal(repo, meters, directory.toString(), limit); }
    private UsageEvent event(UUID attempt) {
        return new UsageEvent(null, null, null, UUID.randomUUID(), "model", "provider",
                10, 20, 30, new BigDecimal("0.123456"), false, "trace", 200, null, 42L,
                null, "UPSTREAM", attempt, "OBSERVED");
    }

    @Test void configuredReplayBatchLeavesTheRemainderDurableForTheNextPass() throws Exception {
        try (var ignored = new AutoClose(new UsageJournal(repo, meters, directory.toString(), 10, 1, 1000))) {
            ignored.journal.append(event(UUID.randomUUID()));
            ignored.journal.append(event(UUID.randomUUID()));
            ignored.journal.replay();
            verify(repo, times(1)).saveAndFlush(any());
            assertThat(ignored.journal.pending()).isEqualTo(1);
            ignored.journal.replay();
            verify(repo, times(2)).saveAndFlush(any());
            assertThat(ignored.journal.pending()).isZero();
        }
    }

    @Test void databaseOutageSurvivesRestartAndPreservesAmountsAndTimestamp() throws Exception {
        UsageEvent expected = event(UUID.randomUUID());
        try (var ignored = new AutoClose(open(10))) {
            var journal = ignored.journal;
            journal.append(expected);
            when(repo.existsByEventId(any())).thenThrow(new RuntimeException("db unavailable"));
            journal.replay();
            assertThat(journal.pending()).isEqualTo(1);
        }
        reset(repo);
        try (var ignored = new AutoClose(open(10))) {
            ignored.journal.replay();
            var saved = org.mockito.ArgumentCaptor.forClass(UsageEvent.class);
            verify(repo).saveAndFlush(saved.capture());
            assertThat(saved.getValue().getCostUsd()).isEqualByComparingTo(expected.getCostUsd());
            assertThat(saved.getValue().getCreatedAt()).isEqualTo(expected.getCreatedAt());
            assertThat(saved.getValue().getEventId()).isEqualTo(expected.getAttemptId());
            assertThat(ignored.journal.pending()).isZero();
        }
    }

    @Test void databaseAcknowledgementLostDoesNotInsertTwice() throws Exception {
        try (var ignored = new AutoClose(open(10))) {
            ignored.journal.append(event(UUID.randomUUID()));
            when(repo.existsByEventId(any())).thenReturn(false, true);
            when(repo.saveAndFlush(any())).thenThrow(new RuntimeException("commit acknowledgement lost"));
            ignored.journal.replay();
            assertThat(ignored.journal.pending()).isEqualTo(1);
            ignored.journal.replay();
            verify(repo, times(1)).saveAndFlush(any());
            assertThat(ignored.journal.pending()).isZero();
        }
    }

    @Test void requestIdentityBecomesTheRowIdentityAndStillSettlesTheAttemptIntent() throws Exception {
        try (var ignored = new AutoClose(open(10))) {
            UUID attempt = ignored.journal.begin(TestBundles.expiringAt(null), "model", "provider", null);
            UUID request = UUID.randomUUID();
            UsageEvent settled = event(attempt);
            settled.requestIdentity(request, "caller-trace");
            ignored.journal.append(settled);
            assertThat(settled.getEventId()).as("V52: one client request is one event_id").isEqualTo(request);
            assertThat(ignored.journal.pending())
                    .as("the attempt intent is settled, not left for boot recovery to turn into a second row")
                    .isEqualTo(1);
            ignored.journal.replay();
            var saved = org.mockito.ArgumentCaptor.forClass(UsageEvent.class);
            verify(repo).saveAndFlush(saved.capture());
            assertThat(saved.getValue().getRequestId()).isEqualTo(request);
            assertThat(saved.getValue().getClientRequestId()).isEqualTo("caller-trace");
            assertThat(ignored.journal.pending()).isZero();
        }
    }

    @Test void aFullJournalStillSettlesAnAttemptIntentUnderRequestIdentity() throws Exception {
        try (var ignored = new AutoClose(open(1))) {
            UUID attempt = ignored.journal.begin(TestBundles.expiringAt(null), "model", "provider", null);
            UsageEvent settled = event(attempt);
            settled.requestIdentity(UUID.randomUUID(), null);
            assertThatCode(() -> ignored.journal.append(settled))
                    .as("the provider was already dispatched: settling it must not be refused as a new entry")
                    .doesNotThrowAnyException();
            assertThat(ignored.journal.pending()).isEqualTo(1);
        }
    }

    @Test void crashBetweenDispatchAndSettlementRecoversAnExplicitUnknown() throws Exception {
        UUID attempt;
        try (var ignored = new AutoClose(open(10))) {
            attempt = ignored.journal.begin(TestBundles.expiringAt(null), "actual-model", "provider", null);
            ignored.journal.replay();
            verifyNoInteractions(repo); // active intents cannot be prematurely published
        }
        try (var ignored = new AutoClose(open(10))) {
            ignored.journal.replay();
            var saved = org.mockito.ArgumentCaptor.forClass(UsageEvent.class);
            verify(repo).saveAndFlush(saved.capture());
            assertThat(saved.getValue().getAttemptId()).isEqualTo(attempt);
            assertThat(saved.getValue().getModel()).isEqualTo("actual-model");
            assertThat(saved.getValue().getUsageProvenance()).isEqualTo("UNKNOWN");
            assertThat(saved.getValue().getErrorType()).isEqualTo("accounting_interrupted");
        }
    }

    @Test void fullJournalRefusesNewDispatchButCanSettleExistingIntent() throws Exception {
        try (var ignored = new AutoClose(open(1))) {
            var journal = ignored.journal;
            UUID attempt = journal.begin(TestBundles.expiringAt(null), "model", "provider", null);
            assertThatThrownBy(() -> journal.begin(TestBundles.expiringAt(null), "model", "provider", null))
                    .isInstanceOf(UsageJournal.JournalUnavailableException.class);
            journal.append(event(attempt));
            assertThat(journal.pending()).isEqualTo(1);
            journal.replay();
            assertThat(journal.pending()).isZero();
        }
    }

    @Test void settledFileWinsWhenCrashLeavesBothFiles() throws Exception {
        UUID attempt;
        byte[] intent;
        try (var ignored = new AutoClose(open(10))) {
            attempt = ignored.journal.begin(TestBundles.expiringAt(null), "model", "provider", null);
            intent = Files.readAllBytes(directory.resolve(attempt + ".intent"));
            ignored.journal.append(event(attempt));
        }
        Files.write(directory.resolve(attempt + ".intent"), intent);
        try (var ignored = new AutoClose(open(10))) {
            ignored.journal.replay();
            var saved = org.mockito.ArgumentCaptor.forClass(UsageEvent.class);
            verify(repo).saveAndFlush(saved.capture());
            assertThat(saved.getValue().getUsageProvenance()).isEqualTo("OBSERVED");
            assertThat(ignored.journal.pending()).isZero();
        }
    }

    @Test void twoProcessesCannotShareOneJournal() throws Exception {
        try (var ignored = new AutoClose(open(10))) {
            assertThatThrownBy(() -> open(10)).isInstanceOf(java.nio.channels.OverlappingFileLockException.class);
        }
    }

    private record AutoClose(UsageJournal journal) implements AutoCloseable {
        @Override public void close() throws Exception { journal.close(); }
    }
}
