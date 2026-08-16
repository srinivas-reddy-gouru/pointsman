package dev.pointsman.gateway.registry.admin;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;

import java.util.Optional;

/** Reads and bumps the single-row registry version counter (same-transaction as any mutation). */
public interface RegistryVersionRepository extends JpaRepository<RegistryVersion, Integer> {

    @Query("select v.version from RegistryVersion v where v.id = 1")
    Optional<Long> currentVersion();

    /** Bump WITH the mutation, in its transaction — a rolled-back write bumps nothing. */
    @Modifying
    @Query("update RegistryVersion v set v.version = v.version + 1 where v.id = 1")
    int bump();
}
