package dev.pointsman.gateway.quality.audit;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.IdClass;
import jakarta.persistence.Table;

import java.io.Serializable;
import java.time.Instant;
import java.util.Objects;

/**
 * Audit selections DROPPED because the bounded queue was full, tallied per profile and hour (bounded: one row per
 * profile-hour, however heavy the overload). A dropped selection was part of the pre-specified sample, so a sealed
 * cohort over a window with any drops is incomplete - the tally is what lets sealing say so.
 */
@Entity
@Table(name = "quality_audit_drops")
@IdClass(QualityAuditDrop.Key.class)
public class QualityAuditDrop {

    public static class Key implements Serializable {
        private String profileId;
        private Instant hourStart;

        public Key() {
        }

        public Key(String profileId, Instant hourStart) {
            this.profileId = profileId;
            this.hourStart = hourStart;
        }

        @Override
        public boolean equals(Object o) {
            return o instanceof Key k && Objects.equals(profileId, k.profileId) && Objects.equals(hourStart, k.hourStart);
        }

        @Override
        public int hashCode() {
            return Objects.hash(profileId, hourStart);
        }
    }

    @Id
    @Column(name = "profile_id", nullable = false, updatable = false)
    private String profileId;

    @Id
    @Column(name = "hour_start", nullable = false, updatable = false)
    private Instant hourStart;

    @Column(nullable = false)
    private long dropped;

    protected QualityAuditDrop() {
    }

    public String getProfileId() { return profileId; }
    public Instant getHourStart() { return hourStart; }
    public long getDropped() { return dropped; }
}
