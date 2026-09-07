package dev.pointsman.gateway.control;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;

import java.util.Optional;

/** Reads and bumps the single-row control-plane version (same transaction as the control write). */
public interface ControlVersionRepository extends JpaRepository<ControlVersion, Integer> {

    @Query("select v.version from ControlVersion v where v.id = 1")
    Optional<Long> currentVersion();

    /** Bump WITH the mutation, in its transaction - a rolled-back write bumps nothing. */
    @Modifying
    @Query("update ControlVersion v set v.version = v.version + 1 where v.id = 1")
    int bump();
}
