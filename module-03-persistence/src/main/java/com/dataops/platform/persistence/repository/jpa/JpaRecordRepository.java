package com.dataops.platform.persistence.repository.jpa;

import com.dataops.platform.persistence.entity.PersistedRecord;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.JpaSpecificationExecutor;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

@Repository
public interface JpaRecordRepository
        extends JpaRepository<PersistedRecord, Long>,
                JpaSpecificationExecutor<PersistedRecord>,
                JpaRecordRepositoryCustom {

    List<PersistedRecord> findBySourceOrderByIngestedAtDesc(String source);

    /**
     * Paged variant of {@link #findBySourceOrderByIngestedAtDesc(String)}. Spring
     * Data doesn't derive a Pageable overload from the single-arg method name,
     * so it's declared explicitly here. Pagination + ordering both happen in SQL.
     */
    Page<PersistedRecord> findBySourceOrderByIngestedAtDesc(String source, Pageable pageable);

    @Query("SELECT r FROM PersistedRecord r WHERE r.type = :type ORDER BY r.ingestedAt DESC")
    List<PersistedRecord> findByTypeCustom(String type);

    /**
     * Count of records for one source. Aggregation happens in SQL; the caller
     * never materialises the rows.
     */
    long countBySource(String source);

    /**
     * Per-source counts. When {@code source} is null the result covers every
     * source; otherwise it contains only that source's row.
     */
    @Query("SELECT r.source, COUNT(r) FROM PersistedRecord r "
            + "WHERE (:source IS NULL OR r.source = :source) "
            + "GROUP BY r.source")
    List<Object[]> countGroupedBySource(@Param("source") String source);

    /**
     * Per-type counts, optionally restricted to one source. Used by the
     * analytics stats endpoint so type distribution does not require loading
     * every record into the JVM.
     */
    @Query("SELECT r.type, COUNT(r) FROM PersistedRecord r "
            + "WHERE (:source IS NULL OR r.source = :source) "
            + "GROUP BY r.type")
    List<Object[]> countGroupedByType(@Param("source") String source);

    /**
     * Bounded window of the most recent records (newest first), optionally
     * restricted to one source. The {@link Pageable} is used purely as a
     * limit; the ordering is fixed in the query so callers cannot accidentally
     * turn the bounded window into a full-table scan.
     */
    @Query("SELECT r FROM PersistedRecord r "
            + "WHERE (:source IS NULL OR r.source = :source) "
            + "ORDER BY r.ingestedAt DESC, r.id DESC")
    List<PersistedRecord> findRecentRecords(@Param("source") String source, Pageable pageable);

    /**
     * Looks up the record previously stored for a client-supplied idempotency
     * key. Idempotency keys are scoped to their source, matching the
     * {@code uq_record_source_idempotency} unique constraint.
     *
     * <p>Returns empty when either argument is null/blank so callers can use it
     * unconditionally for non-idempotent requests.
     */
    Optional<PersistedRecord> findBySourceAndIdempotencyKey(String source, String idempotencyKey);

    /**
     * Bulk delete used by the retention policy. {@code clearAutomatically} and
     * {@code flushAutomatically} keep the persistence context consistent with
     * the rows removed by the bulk statement.
     *
     * @param cutoff exclusive upper bound on {@code ingestedAt}; rows strictly
     *               older than this value are deleted
     * @return number of rows deleted
     */
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("DELETE FROM PersistedRecord r WHERE r.ingestedAt < :cutoff")
    int deleteByIngestedAtBefore(@Param("cutoff") LocalDateTime cutoff);
}
