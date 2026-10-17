package dev.pointsman.gateway.routing;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.Optional;

public interface DecisionLogRepository extends JpaRepository<DecisionLogEntry, Long> {

    Optional<DecisionLogEntry> findByDecisionId(String decisionId);

    @Modifying
    @Transactional
    @Query("UPDATE DecisionLogEntry d SET d.reward = :reward, d.latencyMs = :latencyMs, "
            + "d.costUsd = :costUsd, d.rewardComponents = :components, d.rewardAt = :at, "
            + "d.servedArm = :servedArm WHERE d.decisionId = :decisionId")
    int updateReward(@Param("decisionId") String decisionId, @Param("reward") double reward,
                     @Param("latencyMs") Long latencyMs, @Param("costUsd") Double costUsd,
                     @Param("components") String components, @Param("at") Instant at,
                     @Param("servedArm") String servedArm);

    @Modifying
    @Transactional
    @Query("UPDATE DecisionLogEntry d SET d.feedbackScore = :score, d.rewardAt = :at "
            + "WHERE d.decisionId = :decisionId")
    int updateFeedback(@Param("decisionId") String decisionId, @Param("score") double score,
                       @Param("at") Instant at);

    @Modifying
    @Transactional
    @Query("UPDATE DecisionLogEntry d SET d.feedbackScore = NULL, d.rewardAt = :at WHERE d.decisionId = :decisionId")
    int clearFeedback(@Param("decisionId") String decisionId, @Param("at") Instant at);

    // deleteOlderThan retired with DecisionLogger.prune() (retention-a): RetentionService owns the
    // per-tenant, operator-capped purge via batched native SQL.
}
