package io.illg.gateway.identity;

import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;
import java.util.UUID;

/**
 * Spring Data repository for the limit-bearing {@link User}. The resolver fetches a user's limits by
 * id (the authoritative-on-key D3 model: flat fetch, no joins) on an L3 cache miss only.
 */
public interface UserRepository extends JpaRepository<User, UUID> {

    /** Users under an organization (admin listing). */
    List<User> findByOrgId(UUID orgId);

    /** Users under an app (admin listing). */
    List<User> findByAppId(UUID appId);
}
