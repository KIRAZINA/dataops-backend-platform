package com.dataops.platform.persistence.repository.jpa;

import com.dataops.platform.persistence.entity.PersistedRecord;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;

import java.time.Instant;

/**
 * Custom JPA repository fragment for queries that need a PostgreSQL JSONB
 * operator rather than JPQL/Criteria.
 *
 * @see JpaRecordRepository
 */
public interface JpaRecordRepositoryCustom {

    /**
     * Paged lookup using PostgreSQL JSONB containment on
     * {@code persisted_record.payload}:
     * {@code payload @> jsonb_build_object(:payloadKey, :payloadValue)}.
     * The containment predicate is the shape supported by the GIN index
     * {@code idx_record_payload_gin}.
     *
     * <p>All non-payload filters are optional (null/blank ignored). Sorting is
     * restricted to the public API sort properties ({@code ingestedAt},
     * {@code id}); an {@code id} tiebreaker is appended when absent so paging
     * stays deterministic.
     */
    Page<PersistedRecord> findByPayloadFilter(
            String source,
            String type,
            Instant from,
            Instant to,
            String payloadKey,
            String payloadValue,
            Pageable pageable);
}
