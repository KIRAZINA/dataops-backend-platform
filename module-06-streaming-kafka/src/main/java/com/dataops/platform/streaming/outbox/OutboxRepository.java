package com.dataops.platform.streaming.outbox;

import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.time.LocalDateTime;
import java.util.List;

@Repository
public interface OutboxRepository extends JpaRepository<OutboxEvent, Long> {

    /**
     * Pull the next batch of PENDING events in FIFO order using
     * {@code SELECT ... FOR UPDATE SKIP LOCKED} so multiple relay replicas can
     * drain the outbox concurrently: rows locked by another transaction are
     * skipped instead of blocking the poller, preventing both lock contention
     * and duplicate publishes.
     *
     * <p>This must be called inside an active transaction (as
     * {@link OutboxRelayService#processOutbox()} does via
     * {@code @Transactional}) so the row locks are held until the status
     * updates commit.
     *
     * <p>A native query is used instead of a JPQL {@code @Lock(PESSIMISTIC_WRITE)}
     * with the {@code jakarta.persistence.lock.timeout = -2}
     * ({@code LockOptions.SKIP_LOCKED}) hint. Hibernate 6.5's
     * {@code H2Dialect} inherits {@code Dialect.supportsSkipLocked() == false}
     * and therefore renders only {@code ... fetch first ? rows only for update}
     * for that JPQL query on H2, which blocks rather than skips. The explicit
     * native SQL below is accepted by both H2 2.2+ and PostgreSQL and executes
     * the following (status bound as a {@code VARCHAR}, limit bound as an
     * {@code INTEGER}):
     *
     * <pre>{@code
     * SELECT * FROM outbox_event
     *  WHERE status = ?
     *  ORDER BY created_at ASC
     *  LIMIT ?
     *  FOR UPDATE SKIP LOCKED
     * }</pre>
     *
     * <p>Both databases lock only the returned rows and skip any row currently
     * locked by another transaction, so a second poller gets the next unlocked
     * rows (or an empty batch) immediately instead of waiting on a lock timeout.
     *
     * <p>{@link Pageable} is used purely as a {@code limit} carrier — the
     * relay doesn't page through results, it just wants the oldest N.
     */
    default List<OutboxEvent> findBatchForUpdate(OutboxStatus status, Pageable pageable) {
        return findBatchForUpdateSkipLocked(status.name(), pageable.getPageSize());
    }

    @Query(value = "SELECT * FROM outbox_event WHERE status = :status "
            + "ORDER BY created_at ASC LIMIT :limit FOR UPDATE SKIP LOCKED",
            nativeQuery = true)
    List<OutboxEvent> findBatchForUpdateSkipLocked(
            @Param("status") String status, @Param("limit") int limit);

    /**
     * Bulk-delete terminal events older than the cutoff. Used by the cleanup
     * task; intentionally not gated by status so callers pass the status they
     * want to clean (typically {@link OutboxStatus#PUBLISHED}).
     */
    @Modifying
    @Query("DELETE FROM OutboxEvent e WHERE e.status = :status AND e.createdAt < :cutoff")
    int deleteOlderThan(@Param("status") OutboxStatus status, @Param("cutoff") LocalDateTime cutoff);

    /**
     * Number of events currently in {@code status}. Used by the operational
     * {@code GET /api/v1/outbox/stats} endpoint.
     */
    long countByStatus(OutboxStatus status);

    /**
     * Oldest-first page of events in {@code status}. Used by the DLQ listing
     * endpoint so operators see the longest-waiting failures first.
     */
    Page<OutboxEvent> findByStatusOrderByCreatedAtAsc(OutboxStatus status, Pageable pageable);

    /**
     * Requeue every dead-lettered event: {@code FAILED -> PENDING} with the
     * retry counter reset. Returns the number of rows updated so the operator
     * API can report how many events were re-driven.
     */
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("UPDATE OutboxEvent e SET e.status = com.dataops.platform.streaming.outbox.OutboxStatus.PENDING, "
            + "e.retries = 0 WHERE e.status = com.dataops.platform.streaming.outbox.OutboxStatus.FAILED")
    int resetAllFailedToPending();
}
