package dev.pointsman.gateway.identity;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

import java.time.Instant;

/** The single stored fingerprint of the key-hash pepper (V36) - see {@link PepperFingerprintGuard}. */
@Entity
@Table(name = "pepper_fingerprint")
public class PepperFingerprint {

    @Id
    private Integer id;

    @Column(nullable = false)
    private String fingerprint;

    @Column(name = "created_at", nullable = false)
    private Instant createdAt;

    protected PepperFingerprint() {
    }

    public PepperFingerprint(String fingerprint) {
        this.id = 1;
        this.fingerprint = fingerprint;
        this.createdAt = Instant.now();
    }

    public String getFingerprint() {
        return fingerprint;
    }
}
