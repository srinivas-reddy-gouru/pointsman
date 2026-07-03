package io.illg.gateway.identity;

import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;
import java.util.UUID;

/** Spring Data repository for {@link App} (control-plane; low volume). */
public interface AppRepository extends JpaRepository<App, UUID> {

    /** Apps under an organization (admin listing). */
    List<App> findByOrgId(UUID orgId);
}
