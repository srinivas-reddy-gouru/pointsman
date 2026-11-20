package dev.pointsman.gateway.ratelimit;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.IdClass;
import jakarta.persistence.Table;

import java.io.Serializable;
import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

/**
 * The V54 (and V61, V64) budget fence tables as mappings, for two readers only: {@code ddl-auto: validate}, which proves at every
 * boot that the migration and the code agree, and the H2 suite's create-drop schema. Reads and writes go through
 * {@link JdbcBudgetTrustStore}, {@link BudgetFenceInstallation} and the attestation service in plain SQL; nothing
 * loads these entities.
 */
final class BudgetTrustTables {

    private BudgetTrustTables() {
    }

    @Entity
    @Table(name = "budget_trust")
    static class Trust {
        @Id
        @Column(nullable = false)
        private String tag;

        @Column(nullable = false)
        private Long generation;

        @Column(nullable = false)
        private String state;

        @Column(name = "redis_run_id")
        private String redisRunId;

        @Column(name = "max_durable_seq", nullable = false)
        private Long maxDurableSeq;

        @Column(name = "recovery_id")
        private UUID recoveryId;

        @Column(name = "trusted_at")
        private Instant trustedAt;

        @Column(name = "activation_state", nullable = false)
        private String activationState;

        @Column(name = "activation_id")
        private UUID activationId;

        @Column(name = "activation_started_at")
        private Instant activationStartedAt;

        @Column(name = "activation_seq", nullable = false)
        private Long activationSeq;

        @Column(name = "updated_at", nullable = false)
        private Instant updatedAt;

        @Column(name = "fence_reason")
        private String fenceReason;

        protected Trust() {
        }
    }

    @Entity
    @Table(name = "budget_counter_init")
    @IdClass(CounterInit.Key.class)
    static class CounterInit {
        @Id
        @Column(name = "counter_key", nullable = false)
        private String counterKey;

        @Id
        @Column(nullable = false)
        private Long generation;

        @Column(nullable = false)
        private String tag;

        @Column(name = "bucket_id", nullable = false)
        private String bucketId;

        @Column(name = "recovery_id")
        private UUID recoveryId;

        @Column(name = "initial_micros", nullable = false)
        private Long initialMicros;

        @Column(nullable = false)
        private String basis;

        @Column(name = "evidence_ref")
        private String evidenceRef;

        @Column(name = "created_at", nullable = false)
        private Instant createdAt;

        protected CounterInit() {
        }

        static class Key implements Serializable {
            private String counterKey;
            private Long generation;

            protected Key() {
            }

            @Override
            public boolean equals(Object o) {
                return o instanceof Key k && Objects.equals(counterKey, k.counterKey)
                        && Objects.equals(generation, k.generation);
            }

            @Override
            public int hashCode() {
                return Objects.hash(counterKey, generation);
            }
        }
    }

    /** V64 (Step 3, B3/B4): the held records an attestation included, per counter. */
    @Entity
    @Table(name = "budget_held_inclusion")
    @IdClass(HeldInclusion.Key.class)
    static class HeldInclusion {
        @Id
        @Column(name = "event_id", nullable = false)
        private UUID eventId;

        @Id
        @Column(name = "counter_key", nullable = false)
        private String counterKey;

        @Id
        @Column(name = "recovery_id", nullable = false)
        private UUID recoveryId;

        @Column(nullable = false)
        private String tag;

        @Column(nullable = false)
        private Long generation;

        @Column(name = "cost_micros", nullable = false)
        private Long costMicros;

        @Column(nullable = false)
        private String sha256;

        @Column(name = "included_at", nullable = false)
        private Instant includedAt;

        protected HeldInclusion() {
        }

        static class Key implements Serializable {
            private UUID eventId;
            private String counterKey;
            private UUID recoveryId;

            protected Key() {
            }

            @Override
            public boolean equals(Object o) {
                return o instanceof Key k && Objects.equals(eventId, k.eventId) && Objects.equals(counterKey, k.counterKey)
                        && Objects.equals(recoveryId, k.recoveryId);
            }

            @Override
            public int hashCode() {
                return Objects.hash(eventId, counterKey, recoveryId);
            }
        }
    }

    @Entity
    @Table(name = "budget_fence_install")
    static class Install {
        @Id
        @Column(nullable = false)
        private Short id;

        @Column(name = "installed_at", nullable = false)
        private Instant installedAt;

        @Column(name = "redis_run_id", nullable = false)
        private String redisRunId;

        @Column(name = "tags_adopted", nullable = false)
        private Integer tagsAdopted;

        @Column(name = "counters_adopted", nullable = false)
        private Integer countersAdopted;

        protected Install() {
        }
    }

    /** V61: a durable restore / counter-loss boundary ({@link BudgetRecoveryBoundary}). */
    @Entity
    @Table(name = "budget_recovery_boundary")
    static class RecoveryBoundary {
        @Id
        @Column(nullable = false)
        private UUID id;

        @Column(nullable = false)
        private String source;

        @Column(name = "source_ref", nullable = false)
        private String sourceRef;

        @Column(name = "boundary_at", nullable = false)
        private Instant boundaryAt;

        @Column(name = "recorded_at", nullable = false)
        private Instant recordedAt;

        @Column(name = "closed_at")
        private Instant closedAt;

        @Column(name = "closed_by")
        private String closedBy;

        @Column(name = "closed_reason")
        private String closedReason;

        @Column(name = "membership_recorded", nullable = false)
        private Boolean membershipRecorded;

        protected RecoveryBoundary() {
        }
    }

    /** V62: the scopes that existed when a boundary was recorded (review 46, R46-1). */
    @Entity
    @Table(name = "budget_recovery_scope")
    @IdClass(RecoveryScope.Key.class)
    static class RecoveryScope {
        @Id
        @Column(name = "boundary_id", nullable = false)
        private UUID boundaryId;

        @Id
        @Column(name = "scope_id", nullable = false)
        private UUID scopeId;

        protected RecoveryScope() {
        }

        static class Key implements Serializable {
            private UUID boundaryId;
            private UUID scopeId;

            protected Key() {
            }

            @Override
            public boolean equals(Object o) {
                return o instanceof Key k && Objects.equals(boundaryId, k.boundaryId) && Objects.equals(scopeId, k.scopeId);
            }

            @Override
            public int hashCode() {
                return Objects.hash(boundaryId, scopeId);
            }
        }
    }
}
