package dev.pointsman.gateway.cache;

import org.springframework.data.jpa.repository.JpaRepository;

import java.util.UUID;

/** Spring Data repository for the sampled cache-hit trail (graded offline; see V4 migration notes). */
public interface CacheHitSampleRepository extends JpaRepository<CacheHitSample, UUID> {
}
