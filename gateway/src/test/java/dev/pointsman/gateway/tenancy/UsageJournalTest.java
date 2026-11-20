package dev.pointsman.gateway.tenancy;

import dev.pointsman.gateway.identity.TestBundles;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class UsageJournalTest {
    @TempDir Path directory;
    private final UsageEventRepository repo = mock(UsageEventRepository.class);
    private final SimpleMeterRegistry meters = new SimpleMeterRegistry();

    private final java.util.List<UsageJournal> opened = new java.util.ArrayList<>();
    @org.junit.jupiter.api.AfterEach void closeJournals() throws Exception {
        for (UsageJournal journal : opened) journal.close();
    }
    private UsageJournal open(int limit) throws Exception { return open(limit, 100, 1000); }
    private UsageJournal open(int limit, int batch, long interval) throws Exception {
        UsageJournal journal = new UsageJournal(repo, meters, directory.toString(), limit, batch, interval);
        opened.add(journal); return journal;
    }
    private Path record(String name) throws Exception {
        try (var paths = Files.walk(directory, 2)) {
            return paths.filter(Files::isRegularFile).filter(p -> p.getFileName().toString().equals(name)
                    || (name.endsWith(".unreadable") && p.getFileName().toString().startsWith(name.substring(0, name.length() - 11))
                        && p.getFileName().toString().endsWith(".unreadable")))
                    .findFirst().orElse(directory.resolve(name));
        }
    }
    private UsageEvent event(UUID attempt) {
        return new UsageEvent(null, null, null, UUID.randomUUID(), "model", "provider",
                10, 20, 30, new BigDecimal("0.123456"), false, "trace", 200, null, 42L,
                null, "UPSTREAM", attempt, "OBSERVED");
    }

    private final ProviderDispatchRepository dispatches = mock(ProviderDispatchRepository.class);

    private UsageJournal openWithDispatches(int limit) throws Exception {
        UsageJournal journal = open(limit);
        journal.setDispatchRepository(dispatches);
        return journal;
    }

    private ProviderDispatch dispatchIntent(UUID dispatchId, UUID requestId) {
        return new ProviderDispatch(dispatchId, requestId, 1, 1, 1, null, null, null, UUID.randomUUID(),
                "provider", "model", null, false, java.time.Instant.now(), null,
                ProviderDispatch.Outcome.UNKNOWN, null, null, null, null, null, "UNKNOWN");
    }

    private ProviderDispatch dispatchObserved(UUID dispatchId, UUID requestId) {
        return new ProviderDispatch(dispatchId, requestId, 1, 1, 1, null, null, null, UUID.randomUUID(),
                "provider", "model", null, false, java.time.Instant.now(), java.time.Instant.now(),
                ProviderDispatch.Outcome.OBSERVED, 200, null, 25, 50, new BigDecimal("0.000035"), "OBSERVED");
    }

    /** Two-hour mixed soak, 16-17 September: a client left a stream whose settlement was already running on the Reactor
     *  worker; the dispose interrupted that thread, the journal's interruptible FileChannel closed
     *  (ClosedByInterruptException), the settlement was refused as "journal unavailable" and the request's budget
     *  reservation stayed held. A durable accounting record must not be abandoned because its caller was interrupted -
     *  and the caller's interrupt must survive for whatever it meant to stop. */
    @Test void aRecordWrittenByAnInterruptedCallerIsStillDurableAndTheInterruptIsKept() throws Exception {
        try (var ignored = new AutoClose(open(10))) {
            Thread.currentThread().interrupt();
            try {
                ignored.journal.append(event(UUID.randomUUID()));
                assertThat(Thread.currentThread().isInterrupted()).as("the caller's interrupt is preserved").isTrue();
            } finally {
                Thread.interrupted();   // never leak the interrupt into the rest of the suite
            }
            assertThat(ignored.journal.pending()).as("the record is on disk").isEqualTo(1);
            assertThat(meters.counter("gateway.usage.journal.failures").count()).isZero();

            UUID dispatch = UUID.randomUUID();
            UUID request = UUID.randomUUID();
            Thread.currentThread().interrupt();
            try {
                ignored.journal.beginDispatch(dispatchIntent(dispatch, request));
            } finally {
                Thread.interrupted();
            }
            assertThat(meters.counter("gateway.usage.journal.failures").count()).isZero();
        }
    }

    /** 15 September replay-capacity measurement: one batch per interval capped delivery below what a gateway writes, so
     *  the journal filled. A pass now drains the backlog, the batch size only sizing each round. (Adapted: this test used
     *  to pin one batch per pass.) */
    @Test void aReplayPassDrainsTheWholeBacklogInConfiguredBatches() throws Exception {
        try (var ignored = new AutoClose(open(10, 1, 1000))) {
            ignored.journal.append(event(UUID.randomUUID()));
            ignored.journal.append(event(UUID.randomUUID()));
            ignored.journal.append(event(UUID.randomUUID()));
            ignored.journal.replay();
            verify(repo, times(3)).saveAndFlush(any());
            assertThat(ignored.journal.pending()).isZero();
        }
    }

    /**
     * v1 qualification gate 5 (Q05.08, 25 September 2026): a journal copy with a truncated record - restored from a bad
     * copy, or cut by a crash - must fail clearly and keep the evidence, and must not stop the journal. Measured before by
     * reading: a record that cannot be parsed aborted the whole replay pass and was kept in place, so every pass stopped
     * at it again, every record listed after it was never delivered, and the journal filled until admission refused.
     * The unreadable record is set aside, byte for byte, under a name replay does not list, counted and named in the log.
     */
    @Test void anUnreadableRecordIsSetAsideIntactAndTheRestOfTheJournalStillDelivers() throws Exception {
        String corrupt = UUID.randomUUID() + ".json";
        byte[] truncated = "{\"eventId\":\"0b1e2c3d-4e5f-6a7b-8c9d-0e1f2a3b4c5d\",\"model\":\"mod".getBytes();
        Files.write(record(corrupt), truncated);
        try (var ignored = new AutoClose(open(10, 1, 1000))) {
            for (int i = 0; i < 5; i++) ignored.journal.append(event(UUID.randomUUID()));

            for (int pass = 0; pass < 3; pass++) ignored.journal.replay();

            verify(repo, times(5)).saveAndFlush(any());
            assertThat(Files.exists(record(corrupt))).as("no longer listed for replay").isFalse();
            Path aside = record(corrupt + ".unreadable");
            assertThat(aside).as("kept, not deleted").exists();
            assertThat(Files.readAllBytes(aside)).as("byte for byte").isEqualTo(truncated);
            assertThat(meters.counter("gateway.usage.journal.unreadable").count()).isEqualTo(1.0);
            assertThat(ignored.journal.pending()).as("everything readable was delivered").isZero();
        }
    }

    /** Review of the stores smoke: fixed-delay @Scheduled jobs share one scheduler thread, so a replay pass draining a
     *  backlog delayed the cache guard and the budget store checks. Replay runs on the journal's own thread instead. */
    @Test void replayRunsOnTheJournalsOwnThreadNotTheSharedScheduler() throws Exception {
        assertThat(UsageJournal.class.getMethod("replay")
                .isAnnotationPresent(org.springframework.scheduling.annotation.Scheduled.class))
                .as("replay must not be a job on the shared scheduler").isFalse();
        try (var ignored = new AutoClose(open(10, 100, 20))) {
            var replayThread = new java.util.concurrent.atomic.AtomicReference<String>();
            when(repo.saveAndFlush(any())).thenAnswer(inv -> {
                replayThread.set(Thread.currentThread().getName());
                return null;
            });
            ignored.journal.startReplay();
            ignored.journal.append(event(UUID.randomUUID()));
            org.awaitility.Awaitility.await().atMost(java.time.Duration.ofSeconds(5))
                    .until(() -> ignored.journal.pending() == 0);
            assertThat(replayThread.get()).isEqualTo("usage-journal-replay");
        }
    }

    @Test void aFailedDeliveryStopsThePassAndLeavesTheRestDurable() throws Exception {
        try (var ignored = new AutoClose(open(10, 1, 1000))) {
            ignored.journal.append(event(UUID.randomUUID()));
            ignored.journal.append(event(UUID.randomUUID()));
            ignored.journal.append(event(UUID.randomUUID()));
            when(repo.existsByEventId(any())).thenReturn(false).thenThrow(new RuntimeException("db unavailable"));
            ignored.journal.replay();
            verify(repo, times(1)).saveAndFlush(any());
            assertThat(ignored.journal.pending()).as("the pass stopped at the failure").isEqualTo(2);
            reset(repo);
            ignored.journal.replay();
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

    /** A counter that is only created on its first increment is absent from every scrape of a clean run, and an
     *  absent counter cannot be told from one that stayed at zero. The three journal counters exist from construction. */
    @Test void journalCountersAreExportedFromConstructionNotFromTheFirstFailure() throws Exception {
        try (var ignored = new AutoClose(open(10))) {
            for (String name : List.of("gateway.usage.journal.delivered", "gateway.usage.journal.failures",
                    "gateway.usage.journal.replay_failures")) {
                assertThat(meters.find(name).counter()).as(name + " registered at construction").isNotNull();
                assertThat(meters.find(name).counter().count()).isZero();
            }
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
            intent = Files.readAllBytes(record(attempt + ".intent"));
            ignored.journal.append(event(attempt));
        }
        Files.write(record(attempt + ".intent"), intent);
        try (var ignored = new AutoClose(open(10))) {
            ignored.journal.replay();
            var saved = org.mockito.ArgumentCaptor.forClass(UsageEvent.class);
            verify(repo).saveAndFlush(saved.capture());
            assertThat(saved.getValue().getUsageProvenance()).isEqualTo("OBSERVED");
            assertThat(ignored.journal.pending()).isZero();
        }
    }

    // ── V52 dispatch records (physical-attempt accounting, slice A3) ──────────

    @Test void aDispatchIntentRecoversAsAnUnknownDispatchAfterACrash() throws Exception {
        UUID dispatch = UUID.randomUUID();
        try (var ignored = new AutoClose(openWithDispatches(10))) {
            ignored.journal.beginDispatch(dispatchIntent(dispatch, UUID.randomUUID()));
            ignored.journal.replay();
            verifyNoInteractions(dispatches);   // an open send is never published before it settles
        }
        try (var ignored = new AutoClose(openWithDispatches(10))) {
            ignored.journal.replay();
            var saved = org.mockito.ArgumentCaptor.forClass(ProviderDispatch.class);
            verify(dispatches).saveAndFlush(saved.capture());
            assertThat(saved.getValue().getDispatchId()).isEqualTo(dispatch);
            assertThat(saved.getValue().getOutcome()).isEqualTo(ProviderDispatch.Outcome.UNKNOWN);
            assertThat(saved.getValue().getPromptTokens()).as("unknown is not zero").isNull();
            assertThat(saved.getValue().getCostUsd()).as("unknown is not zero").isNull();
            verify(repo, never()).saveAndFlush(any());
            assertThat(ignored.journal.pending()).isZero();
        }
    }

    @Test void aSettledDispatchReplaysToItsOwnRepositoryExactlyOnce() throws Exception {
        try (var ignored = new AutoClose(openWithDispatches(10))) {
            UUID request = UUID.randomUUID();
            UUID dispatch = UUID.randomUUID();
            ignored.journal.beginDispatch(dispatchIntent(dispatch, request));
            ignored.journal.settleDispatch(dispatchObserved(dispatch, request));
            when(dispatches.existsByDispatchId(dispatch)).thenReturn(false, true);
            when(dispatches.saveAndFlush(any())).thenThrow(new RuntimeException("commit acknowledgement lost"));
            ignored.journal.replay();
            assertThat(ignored.journal.pending()).isEqualTo(1);
            ignored.journal.replay();
            verify(dispatches, times(1)).saveAndFlush(any());
            verify(repo, never()).saveAndFlush(any());
            assertThat(ignored.journal.pending()).isZero();
        }
    }

    @Test void requestAndDispatchRecordsNeverCollide() throws Exception {
        try (var ignored = new AutoClose(openWithDispatches(10))) {
            var journal = ignored.journal;
            UUID request = UUID.randomUUID();
            UUID dispatch = UUID.randomUUID();
            journal.beginRequest(TestBundles.expiringAt(null), new RequestIdentity(request, null), "model", "provider");
            journal.beginDispatch(dispatchIntent(dispatch, request));
            journal.settleDispatch(dispatchObserved(dispatch, request));
            UsageEvent row = event(dispatch);
            row.requestIdentity(request, null);
            journal.append(row);
            assertThat(journal.pending()).as("one request row and one dispatch record, no intents left").isEqualTo(2);
            journal.replay();
            verify(repo, times(1)).saveAndFlush(any());
            verify(dispatches, times(1)).saveAndFlush(any());
            assertThat(journal.pending()).isZero();
        }
    }

    @Test void aFullJournalRefusesANewDispatchButSettlesAnExistingOne() throws Exception {
        try (var ignored = new AutoClose(openWithDispatches(1))) {
            var journal = ignored.journal;
            UUID first = UUID.randomUUID();
            UUID firstRequest = UUID.randomUUID();
            journal.beginDispatch(dispatchIntent(first, firstRequest));
            assertThatThrownBy(() -> journal.beginDispatch(dispatchIntent(UUID.randomUUID(), UUID.randomUUID())))
                    .isInstanceOf(UsageJournal.JournalUnavailableException.class);
            assertThatCode(() -> journal.settleDispatch(dispatchObserved(first, firstRequest)))
                    .as("the provider was already dispatched: settling it must not be refused as a new entry")
                    .doesNotThrowAnyException();
            assertThat(journal.pending()).isEqualTo(1);
        }
    }

    /** Found by the dependency-outage drill (V52 rerun): a limit of 5 admitted one or two requests with the
     *  database healthy, because each request's dispatch files were counted as entries of their own. */
    @Test void capacityCountsClientRequestsNotTheirSends() throws Exception {
        try (var ignored = new AutoClose(openWithDispatches(2))) {
            var journal = ignored.journal;
            UUID first = UUID.randomUUID();
            journal.beginRequest(TestBundles.expiringAt(null), new RequestIdentity(first, null), "model", "provider");
            for (int send = 0; send < 3; send++) {   // a retried, laddered request: three physical sends
                UUID dispatch = UUID.randomUUID();
                journal.beginDispatch(dispatchIntent(dispatch, first));
                journal.settleDispatch(dispatchObserved(dispatch, first));
            }
            UsageEvent row = event(UUID.randomUUID());
            row.requestIdentity(first, null);
            journal.append(row);
            assertThat(journal.pending()).as("one request row and three dispatch records").isEqualTo(4);
            assertThatCode(() -> journal.beginRequest(TestBundles.expiringAt(null),
                    new RequestIdentity(UUID.randomUUID(), null), "model", "provider"))
                    .as("the second client request fits a limit of 2 however many sends the first made")
                    .doesNotThrowAnyException();
            assertThatThrownBy(() -> journal.beginRequest(TestBundles.expiringAt(null),
                    new RequestIdentity(UUID.randomUUID(), null), "model", "provider"))
                    .as("a third client request does not")
                    .isInstanceOf(UsageJournal.JournalUnavailableException.class);
        }
    }

    /** Review of e8a52182 (P1): with the request row delivered and its dispatch records still pending, the
     *  request's slot was released, so a limit of 1 admitted request after request, each leaving an orphan. */
    @Test void aRequestKeepsItsSlotUntilItsDispatchRecordsAreDelivered() throws Exception {
        try (var ignored = new AutoClose(openWithDispatches(1))) {
            var journal = ignored.journal;
            UUID first = UUID.randomUUID();
            UUID dispatch = UUID.randomUUID();
            journal.beginRequest(TestBundles.expiringAt(null), new RequestIdentity(first, null), "model", "provider");
            journal.beginDispatch(dispatchIntent(dispatch, first));
            UsageEvent row = event(UUID.randomUUID());
            row.requestIdentity(first, null);
            journal.append(row);
            journal.replay();   // the request row is delivered while its send is still open (an intent never replays)
            verify(repo).saveAndFlush(any());
            journal.settleDispatch(dispatchObserved(dispatch, first));
            when(dispatches.saveAndFlush(any())).thenThrow(new RuntimeException("dispatch table unavailable"));
            journal.replay();
            assertThat(journal.pending()).as("the request row delivered; its dispatch record did not").isEqualTo(1);

            assertThatThrownBy(() -> journal.beginRequest(TestBundles.expiringAt(null),
                    new RequestIdentity(UUID.randomUUID(), null), "model", "provider"))
                    .as("an undelivered dispatch record still holds its request's slot")
                    .isInstanceOf(UsageJournal.JournalUnavailableException.class);

            reset(dispatches);
            journal.replay();
            assertThat(journal.pending()).isZero();
            assertThatCode(() -> journal.beginRequest(TestBundles.expiringAt(null),
                    new RequestIdentity(UUID.randomUUID(), null), "model", "provider"))
                    .as("the slot frees once every record of the request is delivered")
                    .doesNotThrowAnyException();
        }
    }

    @Test void aSendUnderALiveRequestIsNeverRefusedByCapacity() throws Exception {
        try (var ignored = new AutoClose(openWithDispatches(1))) {
            var journal = ignored.journal;
            UUID request = UUID.randomUUID();
            journal.beginRequest(TestBundles.expiringAt(null), new RequestIdentity(request, null), "model", "provider");
            assertThatCode(() -> {
                journal.beginDispatch(dispatchIntent(UUID.randomUUID(), request));
                journal.beginDispatch(dispatchIntent(UUID.randomUUID(), request));   // the retry
            }).as("the request was admitted: its sends ride on its slot").doesNotThrowAnyException();
            assertThatThrownBy(() -> journal.beginDispatch(dispatchIntent(UUID.randomUUID(), UUID.randomUUID())))
                    .as("a send with no admitted request still counts against a full journal")
                    .isInstanceOf(UsageJournal.JournalUnavailableException.class);
        }
    }

    @Test void aRequestIntentIsWrittenOncePerRequest() throws Exception {
        try (var ignored = new AutoClose(openWithDispatches(10))) {
            RequestIdentity identity = new RequestIdentity(UUID.randomUUID(), "caller");
            ignored.journal.beginRequest(TestBundles.expiringAt(null), identity, "model", "provider");
            ignored.journal.beginRequest(TestBundles.expiringAt(null), identity, "model", "provider");
            assertThat(ignored.journal.pending()).isEqualTo(1);
        }
    }

    // ── concurrency (15 September soak smoke: the journal serialized every request of a gateway) ──────────

    /** Two requests' durable writes must be able to be in flight at the same moment. Under a journal-wide monitor the
     *  second writer cannot reach its flush while the first waits at its own, and the barrier times out. */
    @Test void writesOfDifferentRequestsAreNotSerialized() throws Exception {
        try (var ignored = new AutoClose(openWithDispatches(10))) {
            var journal = ignored.journal;
            var bothFlushing = new java.util.concurrent.CyclicBarrier(2);
            journal.flushGate(base -> {
                try {
                    bothFlushing.await(10, java.util.concurrent.TimeUnit.SECONDS);
                } catch (Exception e) {
                    throw new IllegalStateException("the other request's write never reached its flush", e);
                }
            });
            var pool = java.util.concurrent.Executors.newFixedThreadPool(2);
            try {
                var first = pool.submit(() -> journal.beginRequest(TestBundles.expiringAt(null),
                        new RequestIdentity(UUID.randomUUID(), null), "model", "provider"));
                var second = pool.submit(() -> journal.beginRequest(TestBundles.expiringAt(null),
                        new RequestIdentity(UUID.randomUUID(), null), "model", "provider"));
                assertThatCode(() -> first.get(30, java.util.concurrent.TimeUnit.SECONDS)).doesNotThrowAnyException();
                assertThatCode(() -> second.get(30, java.util.concurrent.TimeUnit.SECONDS)).doesNotThrowAnyException();
            } finally {
                pool.shutdownNow();
            }
            assertThat(journal.pending()).isEqualTo(2);
        }
    }

    /** Capacity is checked and reserved in one step: concurrent new requests never take more slots than exist. */
    @Test void concurrentNewRequestsNeverExceedCapacity() throws Exception {
        int limit = 5, writers = 48;
        try (var ignored = new AutoClose(openWithDispatches(limit))) {
            var journal = ignored.journal;
            var start = new java.util.concurrent.CountDownLatch(1);
            var admitted = new java.util.concurrent.atomic.AtomicInteger();
            var refused = new java.util.concurrent.atomic.AtomicInteger();
            var pool = java.util.concurrent.Executors.newFixedThreadPool(writers);
            try {
                var done = new java.util.ArrayList<java.util.concurrent.Future<?>>();
                for (int i = 0; i < writers; i++) {
                    done.add(pool.submit(() -> {
                        start.await();
                        try {
                            journal.beginRequest(TestBundles.expiringAt(null),
                                    new RequestIdentity(UUID.randomUUID(), null), "model", "provider");
                            admitted.incrementAndGet();
                        } catch (UsageJournal.JournalUnavailableException full) {
                            refused.incrementAndGet();
                        }
                        return null;
                    }));
                }
                start.countDown();
                for (var future : done) future.get(30, java.util.concurrent.TimeUnit.SECONDS);
            } finally {
                pool.shutdownNow();
            }
            assertThat(admitted.get()).as("admitted new requests").isEqualTo(limit);
            assertThat(refused.get()).isEqualTo(writers - limit);
            assertThat(journal.pending()).isEqualTo(limit);
            assertThat(journal.pendingIdentities()).hasSize(limit);
        }
    }

    /** The in-memory slot index must describe the directory exactly: after concurrent requests, sends, settlements and
     *  replay, it equals the index a fresh boot builds from the files, and it empties when everything is delivered. */
    @Test void theSlotIndexAgreesWithTheDirectoryAfterConcurrentTraffic() throws Exception {
        java.util.Set<String> live;
        int requests = 40;
        try (var ignored = new AutoClose(openWithDispatches(1000))) {
            var journal = ignored.journal;
            var pool = java.util.concurrent.Executors.newFixedThreadPool(16);
            var stop = new java.util.concurrent.atomic.AtomicBoolean();
            var replayer = new Thread(() -> { while (!stop.get()) journal.replay(); });
            replayer.start();
            try {
                var done = new java.util.ArrayList<java.util.concurrent.Future<?>>();
                for (int i = 0; i < requests; i++) {
                    boolean settleRow = i % 2 == 0;
                    done.add(pool.submit(() -> {
                        UUID request = UUID.randomUUID();
                        journal.beginRequest(TestBundles.expiringAt(null), new RequestIdentity(request, null), "model", "provider");
                        UUID dispatch = UUID.randomUUID();
                        journal.beginDispatch(dispatchIntent(dispatch, request));
                        journal.settleDispatch(dispatchObserved(dispatch, request));
                        if (settleRow) {
                            UsageEvent row = event(dispatch);
                            row.requestIdentity(request, null);
                            journal.append(row);
                        }
                        return null;
                    }));
                }
                for (var future : done) future.get(60, java.util.concurrent.TimeUnit.SECONDS);
            } finally {
                stop.set(true);
                replayer.join(30_000);
                pool.shutdownNow();
            }
            live = journal.pendingIdentities();
            assertThat(live).as("half the requests never settled their row, so their intents still hold slots")
                    .hasSizeGreaterThanOrEqualTo(requests / 2);
        }
        try (var ignored = new AutoClose(openWithDispatches(1000))) {
            // Boot turns the leftover intents into rows; identities are unchanged, so the rebuilt index must match.
            assertThat(ignored.journal.pendingIdentities()).isEqualTo(live);
            while (ignored.journal.pending() > 0) ignored.journal.replay();
            assertThat(ignored.journal.pendingIdentities()).as("everything delivered frees every slot").isEmpty();
        }
    }

    @Test void twoProcessesCannotShareOneJournal() throws Exception {
        try (var ignored = new AutoClose(open(10))) {
            assertThatThrownBy(() -> open(10)).isInstanceOf(java.nio.channels.OverlappingFileLockException.class);
        }
    }

    // ── One directory force per step (29 October 2026, read-bypass p99 investigation) ─────────────────────────────

    private static int gatePoints(java.util.List<String> points, String point) {
        return (int) points.stream().filter(point::equals).count();
    }

    /** The sync path's lifecycle: request intent with its first dispatch intent (one unit), the settled dispatch
     *  replacing its intent (one unit), the row replacing the request intent (one unit), the delivered row's removal
     *  (one unit): four directory forces where there were seven, and the same files on disk at the end of each step. */
    @Test void aRequestsJournalProtocolForcesItsDirectoryOncePerStep() throws Exception {
        try (var ignored = new AutoClose(openWithDispatches(10))) {
            var journal = ignored.journal;
            java.util.List<String> points = java.util.Collections.synchronizedList(new java.util.ArrayList<>());
            journal.epochGate((point, path) -> points.add(point));
            UUID request = UUID.randomUUID();
            UUID dispatch = UUID.randomUUID();
            RequestIdentity identity = new RequestIdentity(request, "caller");
            journal.beginRequestAndDispatch(TestBundles.expiringAt(null), identity, "model", "provider", dispatchIntent(dispatch, request));
            assertThat(record(request + ".intent")).exists();
            assertThat(record(request + "." + dispatch + ".dispatch.intent")).exists();
            assertThat(gatePoints(points, "beforeDirectoryForce")).as("both intents, one force").isEqualTo(1);
            journal.settleDispatch(dispatchObserved(dispatch, request));
            assertThat(record(request + "." + dispatch + ".dispatch.json")).exists();
            assertThat(record(request + "." + dispatch + ".dispatch.intent")).doesNotExist();
            assertThat(gatePoints(points, "beforeDirectoryForce")).as("the settled record and its intent's unlink, one force").isEqualTo(2);
            UsageEvent row = event(dispatch);
            row.requestIdentity(request, "caller");
            journal.append(row);
            assertThat(record(request + ".json")).exists();
            assertThat(record(request + ".intent")).doesNotExist();
            assertThat(gatePoints(points, "beforeDirectoryForce")).as("the row and the request intent's unlink, one force").isEqualTo(3);
            journal.delivered(request);
            assertThat(record(request + ".json")).doesNotExist();
            assertThat(gatePoints(points, "beforeDirectoryForce")).as("the delivered row's removal keeps its own force").isEqualTo(4);
            assertThat(meters.get("gateway.usage.journal.io.duration").tag("op", "record").timer().count()).isEqualTo(3);
            assertThat(meters.get("gateway.usage.journal.io.duration").tag("op", "delete").timer().count()).isEqualTo(1);
            assertThat(journal.pending()).as("the dispatch record awaits replay; nothing else").isEqualTo(1);
            journal.replay();
            verify(dispatches).saveAndFlush(any());
            assertThat(journal.pending()).isZero();
        }
    }

    /** A failure between a record's rename and the unlink of the one it replaces leaves both files, exactly as a
     *  crash between the two separate units used to; the index still holds both, the permit is released, boot
     *  recovery keeps the settled record and discards the intent, and each record replays once. */
    @Test void aFailureBetweenRenameAndUnlinkLeavesBothFilesAndBootRecoveryKeepsTheSettledOne() throws Exception {
        UUID request = UUID.randomUUID();
        UUID dispatch = UUID.randomUUID();
        try (var ignored = new AutoClose(openWithDispatches(10))) {
            var journal = ignored.journal;
            journal.beginRequestAndDispatch(TestBundles.expiringAt(null), new RequestIdentity(request, null), "model", "provider",
                    dispatchIntent(dispatch, request));
            journal.epochGate((point, path) -> { if (point.equals("beforeUnlink")) throw new java.io.IOException("injected before unlink"); });
            assertThatThrownBy(() -> journal.settleDispatch(dispatchObserved(dispatch, request)))
                    .isInstanceOf(UsageJournal.JournalUnavailableException.class);
            assertThat(record(request + "." + dispatch + ".dispatch.json")).exists();
            assertThat(record(request + "." + dispatch + ".dispatch.intent")).exists();
            UsageEvent row = event(dispatch);
            row.requestIdentity(request, null);
            assertThatThrownBy(() -> journal.append(row)).isInstanceOf(UsageJournal.JournalUnavailableException.class);
            assertThat(record(request + ".json")).exists();
            assertThat(record(request + ".intent")).exists();
            assertThat(journal.pending()).as("every file is still indexed").isEqualTo(4);
            assertThat(journal.ioLimiter().active()).isZero();
            assertThat(journal.ioLimiter().available()).isEqualTo(journal.ioLimiter().concurrency());
        }
        try (var ignored = new AutoClose(openWithDispatches(10))) {
            assertThat(record(request + ".intent")).as("boot recovery: the settled record wins").doesNotExist();
            assertThat(record(request + "." + dispatch + ".dispatch.intent")).doesNotExist();
            assertThat(ignored.journal.pending()).isEqualTo(2);
            ignored.journal.replay();
            var saved = org.mockito.ArgumentCaptor.forClass(UsageEvent.class);
            verify(repo, times(1)).saveAndFlush(saved.capture());
            assertThat(saved.getValue().getEventId()).isEqualTo(request);
            assertThat(saved.getValue().getUsageProvenance()).isEqualTo("OBSERVED");
            var settled = org.mockito.ArgumentCaptor.forClass(ProviderDispatch.class);
            verify(dispatches, times(1)).saveAndFlush(settled.capture());
            assertThat(settled.getValue().getOutcome()).isEqualTo(ProviderDispatch.Outcome.OBSERVED);
            assertThat(ignored.journal.pending()).isZero();
        }
    }

    /** The fused begin writes the request intent once: a retry's send writes only its own; a full journal refuses a
     *  NEW request before writing anything, never a live request's further sends; a dispatch under another request's
     *  identity is refused as a programming error. */
    @Test void beginRequestAndDispatchWritesTheRequestIntentOnceAndRefusesOnlyANewRequest() throws Exception {
        try (var ignored = new AutoClose(openWithDispatches(1))) {
            var journal = ignored.journal;
            UUID request = UUID.randomUUID();
            RequestIdentity identity = new RequestIdentity(request, "caller");
            journal.beginRequestAndDispatch(TestBundles.expiringAt(null), identity, "model", "provider", dispatchIntent(UUID.randomUUID(), request));
            journal.beginRequestAndDispatch(TestBundles.expiringAt(null), identity, "model", "provider", dispatchIntent(UUID.randomUUID(), request));
            assertThat(journal.pending()).as("one request intent, two dispatch intents").isEqualTo(3);
            assertThat(meters.get("gateway.usage.journal.io.duration").tag("op", "record").timer().count()).isEqualTo(2);
            UUID other = UUID.randomUUID();
            assertThatThrownBy(() -> journal.beginRequestAndDispatch(TestBundles.expiringAt(null), new RequestIdentity(other, null),
                    "model", "provider", dispatchIntent(UUID.randomUUID(), other)))
                    .isInstanceOf(UsageJournal.JournalUnavailableException.class)
                    .matches(e -> ((UsageJournal.JournalUnavailableException) e).admissionRefused(), "refused at admission, nothing written");
            assertThat(journal.pending()).isEqualTo(3);
            assertThat(record(other + ".intent")).doesNotExist();
            assertThatThrownBy(() -> journal.beginRequestAndDispatch(TestBundles.expiringAt(null), identity, "model", "provider",
                    dispatchIntent(UUID.randomUUID(), other)))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> journal.beginRequestAndDispatch(null, identity, "model", "provider",
                    dispatchIntent(UUID.randomUUID(), request)))
                    .isInstanceOf(IllegalStateException.class);
        }
    }

    /** A crash right after the fused begin recovers both intents: the request as its one 503 row, the send as UNKNOWN. */
    @Test void bothIntentsOfAFusedBeginRecoverAfterACrash() throws Exception {
        UUID request = UUID.randomUUID();
        UUID dispatch = UUID.randomUUID();
        try (var ignored = new AutoClose(openWithDispatches(10))) {
            ignored.journal.beginRequestAndDispatch(TestBundles.expiringAt(null), new RequestIdentity(request, "caller"),
                    "actual-model", "provider", dispatchIntent(dispatch, request));
            ignored.journal.replay();
            verifyNoInteractions(repo, dispatches);   // open intents are never published
        }
        try (var ignored = new AutoClose(openWithDispatches(10))) {
            ignored.journal.replay();
            var row = org.mockito.ArgumentCaptor.forClass(UsageEvent.class);
            verify(repo).saveAndFlush(row.capture());
            assertThat(row.getValue().getEventId()).isEqualTo(request);
            assertThat(row.getValue().getClientRequestId()).isEqualTo("caller");
            assertThat(row.getValue().getModel()).isEqualTo("actual-model");
            assertThat(row.getValue().getErrorType()).isEqualTo("accounting_interrupted");
            assertThat(row.getValue().getUsageProvenance()).isEqualTo("UNKNOWN");
            var send = org.mockito.ArgumentCaptor.forClass(ProviderDispatch.class);
            verify(dispatches).saveAndFlush(send.capture());
            assertThat(send.getValue().getDispatchId()).isEqualTo(dispatch);
            assertThat(send.getValue().getOutcome()).isEqualTo(ProviderDispatch.Outcome.UNKNOWN);
            assertThat(ignored.journal.pending()).isZero();
        }
    }

    /** A replaced name is unlinked only AFTER the unit's directory force: the record replacing it is durable before the
     *  old name goes, on any filesystem whose directory fsync persists the operations issued before it, without relying
     *  on directory operations persisting in issue order (an unlink issued before the force would have). The settled
     *  dispatch and the row each show the same sequence: rename, force, unlink. */
    @Test void aReplacedIntentIsUnlinkedOnlyAfterTheDirectoryForceThatMadeItsReplacementDurable() throws Exception {
        try (var ignored = new AutoClose(openWithDispatches(10))) {
            var journal = ignored.journal;
            java.util.List<String> points = java.util.Collections.synchronizedList(new java.util.ArrayList<>());
            UUID request = UUID.randomUUID();
            UUID dispatch = UUID.randomUUID();
            journal.beginRequestAndDispatch(TestBundles.expiringAt(null), new RequestIdentity(request, "caller"), "model", "provider",
                    dispatchIntent(dispatch, request));
            java.util.Set<String> unitPoints = java.util.Set.of("afterRename", "beforeDirectoryForce", "beforeUnlink");
            journal.epochGate((point, path) -> { if (unitPoints.contains(point)) points.add(point); });
            journal.settleDispatch(dispatchObserved(dispatch, request));
            assertThat(points).as("the settled dispatch: rename, ONE force, then the intent's unlink")
                    .containsExactly("afterRename", "beforeDirectoryForce", "beforeUnlink");
            points.clear();
            UsageEvent row = event(dispatch);
            row.requestIdentity(request, "caller");
            journal.append(row);
            assertThat(points).as("the row: rename, ONE force, then the request intent's unlink")
                    .containsExactly("afterRename", "beforeDirectoryForce", "beforeUnlink");
            assertThat(record(request + ".json")).exists();
            assertThat(record(request + ".intent")).doesNotExist();
            assertThat(record(request + "." + dispatch + ".dispatch.intent")).doesNotExist();
        }
    }

    /** The one state a filesystem that persists directory operations out of issue order can add to the fused begin
     *  (a power loss before its single force, so before any send): the dispatch intent durable without the request
     *  intent. It must not stop the journal: boot recovery converts it, replay records the send as UNKNOWN, there is
     *  no request row to write (its identity went with the intent), and nothing is left pending. */
    @Test void aDispatchIntentWithoutItsRequestIntentBootsAndReplaysAsAnUnknownSend() throws Exception {
        UUID request = UUID.randomUUID();
        UUID dispatch = UUID.randomUUID();
        try (var ignored = new AutoClose(openWithDispatches(10))) {
            ignored.journal.beginRequestAndDispatch(TestBundles.expiringAt(null), new RequestIdentity(request, "caller"),
                    "model", "provider", dispatchIntent(dispatch, request));
        }
        Files.delete(record(request + ".intent"));   // the request intent's rename never became durable
        try (var ignored = new AutoClose(openWithDispatches(10))) {
            assertThat(record(request + ".intent")).doesNotExist();
            assertThat(record(request + ".json")).doesNotExist();
            ignored.journal.replay();
            verifyNoInteractions(repo);
            var send = org.mockito.ArgumentCaptor.forClass(ProviderDispatch.class);
            verify(dispatches).saveAndFlush(send.capture());
            assertThat(send.getValue().getDispatchId()).isEqualTo(dispatch);
            assertThat(send.getValue().getRequestId()).isEqualTo(request);
            assertThat(send.getValue().getOutcome()).isEqualTo(ProviderDispatch.Outcome.UNKNOWN);
            assertThat(ignored.journal.pending()).isZero();
        }
    }

    private record AutoClose(UsageJournal journal) implements AutoCloseable {
        @Override public void close() throws Exception { journal.close(); }
    }

    // ── Slice S3: the settled record carries the reservation; replay runs the delivery transaction ────────────────

    /** A delivery double: whether it is on, what it was asked to deliver, and whether it fails. */
    static class FakeDelivery implements SettlementDelivery {
        boolean on = true;
        RuntimeException failure;
        final List<UUID> delivered = new java.util.ArrayList<>();
        @Override public boolean enabled() { return on; }
        @Override public Result deliver(UsageEvent event, UsageEventRepository ledger) {
            if (failure != null) throw failure;
            delivered.add(event.getEventId());
            return result;
        }
        Result result = Result.SETTLED;
    }

    private UsageEvent settling(UUID request) {
        UsageEvent event = event(UUID.randomUUID());
        event.requestIdentity(request, "client-1");
        SettlementReservation s = SettlementTestEvents.reservation("t1", 3,
                SettlementTestEvents.counter(UUID.randomUUID(), "{t1}:limitrule:k:2026-09", "2026-09", 1_000_000, 3, "APPLIED"));
        event.settlement(s);
        return event;
    }

    @Test
    void aSettledRecordWithAReservationReplaysThroughTheDeliveryTransactionNotTheBareInsert() throws Exception {
        UsageJournal journal = open(10);
        FakeDelivery delivery = new FakeDelivery();
        journal.setSettlementDelivery(delivery);
        UUID request = UUID.randomUUID();
        journal.append(settling(request));
        journal.replay();
        assertThat(delivery.delivered).containsExactly(request);
        verify(repo, never()).saveAndFlush(any());
        assertThat(journal.pending()).isZero();
    }

    @Test
    void aFailedDeliveryKeepsTheRecordAndTheNextPassDeliversIt() throws Exception {
        UsageJournal journal = open(10);
        FakeDelivery delivery = new FakeDelivery();
        delivery.failure = new IllegalStateException("connection reset before the commit acknowledgement");
        journal.setSettlementDelivery(delivery);
        UUID request = UUID.randomUUID();
        journal.append(settling(request));
        journal.replay();
        assertThat(journal.pending()).as("the record survives the failed transaction").isEqualTo(1);
        assertThat(meters.counter("gateway.usage.journal.replay_failures").count()).isEqualTo(1);
        delivery.failure = null;
        journal.replay();
        assertThat(delivery.delivered).containsExactly(request);
        assertThat(journal.pending()).isZero();
    }

    @Test
    void deliveredRemovesTheRecordAfterTheTransactionCommittedOnTheRequestPath() throws Exception {
        UsageJournal journal = open(10);
        UUID request = UUID.randomUUID();
        journal.append(settling(request));
        assertThat(Files.exists(record(request + ".json"))).isTrue();
        journal.delivered(request);
        assertThat(Files.exists(record(request + ".json"))).isFalse();
        assertThat(journal.pending()).isZero();
        journal.delivered(request);   // idempotent: a second call finds nothing and fails nothing
        assertThat(meters.counter("gateway.usage.journal.failures").count()).isZero();
    }

    /** The reviewer's sequence: append -> transaction fails -> restart with the manifest OFF -> the ledger row is
     *  delivered and the reservation block is carried over, never dropped -> restart with the manifest ON -> the
     *  reservation completes. No obligation disappears at either restart. */
    @Test
    void theFlagOffThenOnSequencePreservesTheReservationObligation() throws Exception {
        UUID request = UUID.randomUUID();
        UsageJournal first = open(10);
        FakeDelivery failing = new FakeDelivery();
        failing.failure = new IllegalStateException("database unreachable");
        first.setSettlementDelivery(failing);
        first.append(settling(request));
        first.replay();
        assertThat(first.pending()).isEqualTo(1);
        first.close();

        UsageJournal off = open(10);   // restarted with the manifest off: no delivery at all
        off.replay();
        verify(repo).saveAndFlush(any());   // the ledger row landed the ordinary way
        assertThat(Files.exists(record(request + ".json"))).as("the settled record is done").isFalse();
        assertThat(Files.exists(record(request + ".reservation"))).as("the obligation is carried over durably").isTrue();
        assertThat(off.pending()).as("still pending work, still counted").isEqualTo(1);
        assertThat(meters.counter("gateway.usage.journal.reservations_carried").count()).isEqualTo(1);
        off.replay();
        assertThat(Files.exists(record(request + ".reservation"))).as("a pass with the manifest off never deletes it").isTrue();
        off.close();

        UsageJournal on = open(10);   // restarted with the manifest on
        FakeDelivery working = new FakeDelivery() {
            @Override public Result deliver(UsageEvent event, UsageEventRepository ledger) {
                assertThat(event.getSettlement()).as("the carried file is the WHOLE record: the row can be restored").isNotNull();
                assertThat(event.getCostUsd()).isEqualByComparingTo("0.123456");
                return super.deliver(event, ledger);
            }
        };
        on.setSettlementDelivery(working);
        on.replay();
        assertThat(working.delivered).as("the full delivery runs on the carried record").containsExactly(request);
        assertThat(on.pending()).isZero();
        on.close();
    }

    /** The review's probe: 250 carried obligations and one ordinary usage record, a batch of one, the manifest off -
     *  the first version listed both kinds in one batch, skipped the carried file it drew every pass, and never
     *  reached the usage record. */
    @Test
    void carriedObligationsNeverConsumeTheBatchOrdinaryRecordsNeed() throws Exception {
        UsageJournal journal = open(1000, 1, 1000);   // batch of ONE
        journal.setDispatchRepository(dispatches);
        for (int i = 0; i < 250; i++) {
            UUID request = UUID.randomUUID();
            journal.append(settling(request));
            Files.move(record(request + ".json"), record(request + ".json").resolveSibling(request + ".reservation"));
        }
        UUID ordinary = UUID.randomUUID();
        journal.append(event(ordinary));
        UUID dispatchRequest = UUID.randomUUID();
        UUID dispatchId = UUID.randomUUID();
        journal.settleDispatch(dispatchObserved(dispatchId, dispatchRequest));
        journal.replay();   // manifest off: no delivery at all; a batch of one, twice (the pass continues while a batch is full)
        verify(repo, times(1)).saveAndFlush(any());
        verify(dispatches, times(1)).saveAndFlush(any());
        assertThat(Files.exists(record(ordinary + ".json"))).as("the usage record delivered").isFalse();
        assertThat(Files.exists(record(dispatchRequest + "." + dispatchId + ".dispatch.json"))).as("the dispatch record delivered").isFalse();
        assertThat(journal.pending()).as("the 250 carried obligations are all still there").isEqualTo(250);
    }

    /** Rows gone without retention explaining it: the record is the evidence and stays - not a failure, not a stop,
     *  retried after its backoff, and it never blocks the records behind it. */
    @Test
    void aHeldRecordStaysAndIsRetriedWithoutStoppingThePass() throws Exception {
        UsageJournal journal = open(10);
        journal.heldRetryMs = 200;
        FakeDelivery delivery = new FakeDelivery();
        delivery.result = SettlementDelivery.Result.EVIDENCE_HELD;
        journal.setSettlementDelivery(delivery);
        UUID held = UUID.randomUUID();
        journal.append(settling(held));
        UUID behind = UUID.randomUUID();
        journal.append(event(behind));
        journal.replay();
        assertThat(delivery.delivered).containsExactly(held);
        assertThat(Files.exists(record(held + ".json"))).as("kept: the only evidence for its counters").isTrue();
        assertThat(Files.exists(record(behind + ".json"))).as("the record behind it was delivered").isFalse();
        assertThat(meters.counter("gateway.usage.journal.replay_failures").count()).isZero();
        assertThat(meters.counter("gateway.usage.journal.settlements_held").count()).isEqualTo(1);
        journal.replay();
        assertThat(delivery.delivered).as("under its backoff: not retried yet").hasSize(1);
        Thread.sleep(250);
        delivery.result = SettlementDelivery.Result.SETTLED;   // the rows came back (a recovery re-created them)
        journal.replay();
        assertThat(delivery.delivered).hasSize(2);
        assertThat(journal.pending()).isZero();
    }

    /** Step 3, B4 (P3): a held record is listed by name with its settlement, survives a restart as held, and is
     *  archived intact - out of replay, out of its epoch, bytes unchanged under a name carrying their sha256. */
    @Test
    void aHeldRecordIsListedSurvivesARestartAndArchivesIntact() throws Exception {
        UsageJournal journal = open(10);
        FakeDelivery delivery = new FakeDelivery();
        delivery.result = SettlementDelivery.Result.EVIDENCE_HELD;
        journal.setSettlementDelivery(delivery);
        UUID held = UUID.randomUUID();
        journal.append(settling(held));
        byte[] original = Files.readAllBytes(record(held + ".json"));
        assertThat(journal.heldRecords()).as("nothing is held before a delivery said so").isEmpty();
        journal.replay();
        assertThat(journal.heldRecords()).singleElement().satisfies(h -> {
            assertThat(h.eventId()).isEqualTo(held);
            assertThat(h.settlement().tag).isEqualTo("t1");
            assertThat(h.sha256()).hasSize(64);
        });
        journal.close();

        UsageJournal reopened = open(10);   // a restart: the hold is re-established by the first replay pass
        FakeDelivery again = new FakeDelivery();
        again.result = SettlementDelivery.Result.EVIDENCE_HELD;
        reopened.setSettlementDelivery(again);
        reopened.replay();
        assertThat(reopened.heldRecords()).extracting(UsageJournal.HeldRecord::eventId).containsExactly(held);
        String sha = reopened.heldRecords().get(0).sha256();

        assertThat(reopened.archiveHeld(UUID.randomUUID())).as("not held: refused").isEqualTo(UsageJournal.Archive.NOT_HELD);
        assertThat(reopened.archiveHeld(held)).isEqualTo(UsageJournal.Archive.ARCHIVED);
        Path archived = directory.resolve("a").resolve(held + "." + sha + ".held.json");
        assertThat(Files.readAllBytes(archived)).as("archived intact, never rewritten").isEqualTo(original);
        assertThat(java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256")
                .digest(Files.readAllBytes(archived)))).isEqualTo(sha);
        assertThat(reopened.heldRecords()).isEmpty();
        assertThat(reopened.pending()).as("out of replay").isZero();
        assertThat(reopened.archiveHeld(held)).as("a repeat is a no-op").isEqualTo(UsageJournal.Archive.ALREADY_ARCHIVED);
        assertThat(meters.counter("gateway.usage.journal.held_archived").count()).isEqualTo(1);
        reopened.replay();
        assertThat(again.delivered).as("an archived record is never delivered again").hasSize(1);
        reopened.close();

        // a restart with the archive area present boots (an unknown journal directory refuses startup) and replays nothing
        UsageJournal afterArchive = open(10);
        FakeDelivery third = new FakeDelivery();
        afterArchive.setSettlementDelivery(third);
        afterArchive.replay();
        assertThat(third.delivered).isEmpty();
        assertThat(afterArchive.pending()).isZero();
        assertThat(afterArchive.archiveHeld(held)).isEqualTo(UsageJournal.Archive.ALREADY_ARCHIVED);
        assertThat(Files.readAllBytes(archived)).isEqualTo(original);
        afterArchive.close();
    }

    /** Review 49, F4: the archive is read back - read-only - as evidence; anything that cannot be trusted is named. */
    @Test
    void theArchiveIsReadBackAndCorruptOrConflictingFilesAreProblems() throws Exception {
        UsageJournal journal = open(10);
        FakeDelivery delivery = new FakeDelivery();
        delivery.result = SettlementDelivery.Result.EVIDENCE_HELD;
        journal.setSettlementDelivery(delivery);
        UUID first = UUID.randomUUID();
        UUID second = UUID.randomUUID();
        journal.append(settling(first));
        journal.append(settling(second));
        journal.replay();
        assertThat(journal.archiveHeld(first)).isEqualTo(UsageJournal.Archive.ARCHIVED);
        UsageJournal.ArchivedScan clean = journal.archivedHeld();
        assertThat(clean.problems()).isEmpty();
        assertThat(clean.records()).singleElement().satisfies(r -> {
            assertThat(r.eventId()).isEqualTo(first);
            assertThat(r.settlement().tag).isEqualTo("t1");
        });
        assertThat(journal.pending()).as("reading the archive replays nothing").isEqualTo(1);

        Path a = directory.resolve("a");
        Path good = Files.list(a).findFirst().orElseThrow();
        // the same event archived twice under another sha: a conflict
        byte[] altered = (new String(Files.readAllBytes(good)) + " ").getBytes();
        String alteredSha = java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(altered));
        Files.write(a.resolve(first + "." + alteredSha + ".held.json"), altered);
        // bytes that do not match the name's sha256
        Files.write(a.resolve(UUID.randomUUID() + "." + "0".repeat(64) + ".held.json"), "{}".getBytes());
        // a name that is not an archived record
        Files.write(a.resolve("stray.txt"), "x".getBytes());
        // an event that is both held (still in its epoch) and archived
        byte[] heldBytes = Files.readAllBytes(record(second + ".json"));
        String heldSha = java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(heldBytes));
        Files.write(a.resolve(second + "." + heldSha + ".held.json"), heldBytes);

        UsageJournal.ArchivedScan scan = journal.archivedHeld();
        assertThat(scan.problems()).hasSize(4);
        assertThat(String.join("\n", scan.problems()))
                .contains("is also archived as").contains("do not match the name's sha256")
                .contains("not an archived held record").contains("both held and archived");
        assertThat(scan.records()).extracting(UsageJournal.HeldRecord::eventId).containsExactly(first);
        journal.close();
    }

    @Test
    void aRetiredRecordIsDoneAndCounted() throws Exception {
        UsageJournal journal = open(10);
        FakeDelivery delivery = new FakeDelivery();
        delivery.result = SettlementDelivery.Result.RETIRED;
        journal.setSettlementDelivery(delivery);
        UUID request = UUID.randomUUID();
        journal.append(settling(request));
        journal.replay();
        assertThat(journal.pending()).isZero();
        assertThat(meters.counter("gateway.usage.journal.settlements_retired").count()).isEqualTo(1);
    }

    @Test
    void aRecordWithoutAReservationReplaysAsItAlwaysDidEvenWithTheManifestOn() throws Exception {
        UsageJournal journal = open(10);
        FakeDelivery delivery = new FakeDelivery();
        journal.setSettlementDelivery(delivery);
        journal.append(event(UUID.randomUUID()));
        journal.replay();
        verify(repo).saveAndFlush(any());
        assertThat(delivery.delivered).isEmpty();
        assertThat(journal.pending()).isZero();
    }

    @Test
    void theReservationBlockSurvivesTheRoundTripThroughTheRecordFile() throws Exception {
        UsageJournal journal = open(10);
        UUID request = UUID.randomUUID();
        UsageEvent written = settling(request);
        journal.append(written);
        FakeDelivery delivery = new FakeDelivery() {
            @Override public Result deliver(UsageEvent event, UsageEventRepository ledger) {
                assertThat(event.getSettlement()).isNotNull();
                assertThat(event.getSettlement().tag).isEqualTo("t1");
                assertThat(event.getSettlement().counters.get(0).counterReservationId)
                        .isEqualTo(written.getSettlement().counters.get(0).counterReservationId);
                assertThat(event.getSettlement().counters.get(0).legacyAdjustment).isEqualTo("APPLIED");
                return super.deliver(event, ledger);
            }
        };
        journal.setSettlementDelivery(delivery);
        journal.replay();
        assertThat(delivery.delivered).containsExactly(request);
    }

    /** The first in-line run on the S3 code: the request thread removed records the instant their delivery committed,
     *  and a replay pass that had listed them read a missing file and counted 777 replay failures in ten minutes.
     *  A record gone between the listing and the read was delivered by the request path; it is not a failure. */
    @Test
    void aRecordRemovedByTheRequestPathBetweenTheListingAndTheReadIsNotAReplayFailure() throws Exception {
        UsageJournal journal = open(10);
        UUID first = UUID.randomUUID();
        UUID second = UUID.randomUUID();
        journal.append(settling(first));
        journal.append(settling(second));
        FakeDelivery delivery = new FakeDelivery() {
            @Override public Result deliver(UsageEvent event, UsageEventRepository ledger) {
                // While this record is delivered by replay, the request path finishes the OTHER one and removes it (S2).
                UUID other = event.getEventId().equals(first) ? second : first;
                journal.delivered(other);
                return super.deliver(event, ledger);
            }
        };
        journal.setSettlementDelivery(delivery);
        journal.replay();
        assertThat(delivery.delivered).as("the record the request path finished is never replayed").hasSize(1);
        assertThat(meters.counter("gateway.usage.journal.replay_failures").count()).isZero();
        assertThat(journal.pending()).isZero();
        assertThat(journal.pendingIdentities()).as("the slot index agrees with the directory").isEmpty();
    }
}
