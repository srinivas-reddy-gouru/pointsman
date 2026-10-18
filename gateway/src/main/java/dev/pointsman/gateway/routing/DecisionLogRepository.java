package dev.pointsman.gateway.routing;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.List;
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

    /**
     * F4 (closure batch, 18 Oct 2026): THE projection rule for the caller's feedback, decided by the database in one
     * statement. A revision applies only above the stored one; a stored NULL revision is a value recorded before
     * revisions were kept, which any revisioned operation supersedes. So a delayed older rating, an older withdrawal,
     * a same-revision retry or conflict, or a second writer (another instance, a restarted queue) can never regress the
     * row: concurrent updates of one row serialize, and each re-reads the guard. Returns 1 when applied, else 0.
     */
    @Modifying
    @Transactional
    @Query("UPDATE DecisionLogEntry d SET d.feedbackScore = :score, d.feedbackRevision = :revision, "
            + "d.feedbackState = 'rated', d.feedbackOperation = :operation, d.rewardAt = :at "
            + "WHERE d.decisionId = :decisionId AND (d.feedbackRevision IS NULL OR d.feedbackRevision < :revision)")
    int projectRating(@Param("decisionId") String decisionId, @Param("score") double score,
                      @Param("revision") long revision, @Param("operation") String operation,
                      @Param("at") Instant at);

    /** F4: a withdrawal under the same rule - a tombstone that keeps its revision, so null never means "no revision
     *  received" and an older rating cannot reappear after it. */
    @Modifying
    @Transactional
    @Query("UPDATE DecisionLogEntry d SET d.feedbackScore = NULL, d.feedbackRevision = :revision, "
            + "d.feedbackState = 'withdrawn', d.feedbackOperation = :operation, d.rewardAt = :at "
            + "WHERE d.decisionId = :decisionId AND (d.feedbackRevision IS NULL OR d.feedbackRevision < :revision)")
    int projectWithdrawal(@Param("decisionId") String decisionId, @Param("revision") long revision,
                          @Param("operation") String operation, @Param("at") Instant at);

    /** F4: what a not-applied operation met - {revision, operation} of the row, for counting only (the decision to
     *  apply was the UPDATE's). Empty when the row does not exist (sampled out, pruned, or not yet written). */
    @Query("SELECT d.feedbackRevision, d.feedbackOperation FROM DecisionLogEntry d WHERE d.decisionId = :decisionId")
    List<Object[]> feedbackProjection(@Param("decisionId") String decisionId);

    // deleteOlderThan retired with DecisionLogger.prune() (retention-a): RetentionService owns the
    // per-tenant, operator-capped purge via batched native SQL.
}
