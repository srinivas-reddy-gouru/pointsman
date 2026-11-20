package dev.pointsman.gateway.identity;

import org.springframework.data.jpa.repository.JpaRepository;

public interface PepperFingerprintRepository extends JpaRepository<PepperFingerprint, Integer> {
}
