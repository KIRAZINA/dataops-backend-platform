package com.dataops.platform.persistence.service;

import com.dataops.platform.persistence.entity.PersistedRecord;
import com.dataops.platform.persistence.repository.jpa.JpaRecordRepository;
import com.dataops.platform.persistence.repository.jpa.RecordSpecifications;
import com.dataops.platform.persistence.util.PayloadHasher;
import jakarta.persistence.EntityManagerFactory;
import lombok.RequiredArgsConstructor;
import org.hibernate.engine.spi.SessionFactoryImplementor;
import org.hibernate.dialect.PostgreSQLDialect;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.cache.annotation.CacheEvict;
import org.springframework.cache.annotation.Cacheable;
import org.springframework.cache.annotation.Caching;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;
import org.springframework.data.jpa.domain.Specification;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;

@Service
@RequiredArgsConstructor
public class PersistenceService {

    /**
     * Fallback limit for {@link #findRecentRecords(String, int)} when a caller
     * passes a non-positive value.
     */
    private static final int DEFAULT_RECENT_RECORD_LIMIT = 5_000;

    private final JpaRecordRepository jpaRepo;

    /**
     * Used only to detect PostgreSQL for payload-filtered queries. Optional and
     * not part of the constructor so lightweight tests (and minimal Spring
     * contexts without JPA infrastructure) can still construct the service.
     */
    @Autowired(required = false)
    private EntityManagerFactory entityManagerFactory;

    @Transactional
    @Caching(evict = {
            @CacheEvict(cacheNames = "records-by-source", key = "#source"),
            @CacheEvict(cacheNames = {"analytics-stats", "analytics-sorted"}, allEntries = true)
    })
    public PersistedRecord saveViaJpa(String source, String type, Map<String, Object> payload) {
        return saveViaJpa(source, type, payload, null, null, null, null);
    }

    /**
     * Persists a record together with its lineage/integrity metadata.
     *
     * <p>Kept as a separate overload (rather than a mandatory wider signature)
     * so existing callers keep compiling unchanged. When {@code contentHash} is
     * null it is derived deterministically from the payload, so every persisted
     * record has an integrity hash even if the caller did not compute one.
     */
    @Transactional
    @Caching(evict = {
            @CacheEvict(cacheNames = "records-by-source", key = "#source"),
            @CacheEvict(cacheNames = {"analytics-stats", "analytics-sorted"}, allEntries = true)
    })
    public PersistedRecord saveViaJpa(String source, String type, Map<String, Object> payload,
                                      String correlationId, String batchId,
                                      String idempotencyKey, String contentHash) {
        PersistedRecord record = buildRecord(source, type, payload, correlationId, batchId,
                idempotencyKey, contentHash);
        return jpaRepo.save(record);
    }

    @Transactional
    @Caching(evict = {
            @CacheEvict(cacheNames = "records-by-source", key = "#source"),
            @CacheEvict(cacheNames = {"analytics-stats", "analytics-sorted"}, allEntries = true)
    })
    public List<PersistedRecord> saveBatchViaJpa(String source, String type, List<Map<String, Object>> payloads) {
        return saveBatchViaJpa(source, type, payloads, null, null);
    }

    /**
     * Batch insert with a shared {@code batchId} (one value per upload) and a
     * per-record content hash.
     */
    @Transactional
    @Caching(evict = {
            @CacheEvict(cacheNames = "records-by-source", key = "#source"),
            @CacheEvict(cacheNames = {"analytics-stats", "analytics-sorted"}, allEntries = true)
    })
    public List<PersistedRecord> saveBatchViaJpa(String source, String type,
                                                 List<Map<String, Object>> payloads,
                                                 String batchId, String correlationId) {
        List<PersistedRecord> persistedRecords = new ArrayList<>(payloads.size());
        for (Map<String, Object> payload : payloads) {
            persistedRecords.add(buildRecord(source, type, payload, correlationId, batchId, null,
                    PayloadHasher.hash(source, type, payload)));
        }
        // saveAll lets Hibernate batch the INSERTs (hibernate.jdbc.batch_size +
        // hibernate.order_inserts in application.yml) instead of issuing one
        // round-trip per save().
        return jpaRepo.saveAll(persistedRecords);
    }

    @Transactional(readOnly = true)
    public List<PersistedRecord> findAll() {
        return jpaRepo.findAll();
    }

    /**
     * Paged lookup that pushes skip/limit down to the database — it never loads
     * the full record set into memory. This is the read primitive used by the
     * chunked export streams.
     *
     * <p>When the supplied {@link Pageable} is unsorted, a deterministic
     * {@code id ASC} order is applied so successive page reads cannot skip or
     * duplicate rows when timestamps collide.
     */
    @Transactional(readOnly = true)
    public Page<PersistedRecord> findAllPaged(Pageable pageable) {
        Pageable effective = pageable.getSort().isSorted()
                ? pageable
                : PageRequest.of(pageable.getPageNumber(), pageable.getPageSize(),
                        Sort.by(Sort.Direction.ASC, "id"));
        return jpaRepo.findAll(effective);
    }

    /**
     * Paged, filtered lookup driven by a JPA {@link Specification}. All filters
     * (source, type, from, to) are conditional inside the Specification builder:
     * omitted filters contribute no predicate. This is the entry point for the
     * {@code GET /api/v1/records} query API.
     *
     * <p>The supplied {@link Pageable} already carries sort order. Callers are
     * expected to append a stable tiebreaker to the sort themselves
     * (e.g. {@code Sort.by(primary).and(Sort.by("id"))}) so that pages remain
     * deterministic when timestamps collide.
     */
    @Transactional(readOnly = true)
    public Page<PersistedRecord> findRecords(Specification<PersistedRecord> spec, Pageable pageable) {
        return jpaRepo.findAll(spec, pageable);
    }

    /**
     * Paged lookup with optional top-level payload key/value filtering.
     *
     * <p>The payload filter is active only when both {@code payloadKey} and
     * {@code payloadValue} are supplied; when {@code payloadKey} is null the
     * existing Specification path is used unchanged. With a payload filter:
     * <ul>
     *   <li>PostgreSQL executes a native query with
     *       {@code payload @> jsonb_build_object(:payloadKey, :payloadValue)},
     *       which matches a top-level JSON string field and can be satisfied by
     *       the {@code idx_record_payload_gin} GIN index created in Flyway V6.</li>
     *   <li>H2 / fallback databases load records matching the non-payload
     *       Specification in deterministic order (with an {@code id}
     *       tiebreaker), filter top-level payload string fields in memory, then
     *       slice the requested page so {@code totalElements} and paging stay
     *       correct.</li>
     * </ul>
     *
     * <p>Equality is exact and type-consistent with JSONB string containment:
     * a top-level field matches only when its JSON value is a string equal to
     * {@code payloadValue}. Nested keys are not searched.
     */
    @Transactional(readOnly = true)
    public Page<PersistedRecord> findRecords(String source, String type, Instant from, Instant to,
                                             String payloadKey, String payloadValue,
                                             Pageable pageable) {
        Specification<PersistedRecord> spec = RecordSpecifications.withFilters(source, type, from, to);
        if (payloadKey == null) {
            return jpaRepo.findAll(spec, pageable);
        }
        if (isPostgres()) {
            return jpaRepo.findByPayloadFilter(source, type, from, to, payloadKey, payloadValue, pageable);
        }
        return filterPayloadInMemory(spec, payloadKey, payloadValue, pageable);
    }

    private boolean isPostgres() {
        if (entityManagerFactory == null) {
            return false;
        }
        try {
            SessionFactoryImplementor sessionFactory =
                    entityManagerFactory.unwrap(SessionFactoryImplementor.class);
            return sessionFactory.getJdbcServices().getDialect() instanceof PostgreSQLDialect;
        } catch (RuntimeException ex) {
            // Fall back to the safe portable matcher if dialect inspection fails.
            return false;
        }
    }

    private Page<PersistedRecord> filterPayloadInMemory(Specification<PersistedRecord> spec,
                                                        String payloadKey, String payloadValue,
                                                        Pageable pageable) {
        Sort sort = pageable.getSort();
        if (sort == null || !sort.isSorted()) {
            sort = Sort.by(Sort.Direction.ASC, "id");
        } else if (sort.stream().noneMatch(order -> "id".equals(order.getProperty()))) {
            Sort.Order primary = sort.iterator().next();
            sort = sort.and(Sort.by(primary.isAscending() ? Sort.Direction.ASC : Sort.Direction.DESC, "id"));
        }

        List<PersistedRecord> matched = new ArrayList<>();
        for (PersistedRecord record : jpaRepo.findAll(spec, sort)) {
            Map<String, Object> payload = record.getPayload();
            if (payload == null) {
                continue;
            }
            Object actual = payload.get(payloadKey);
            if (actual instanceof String stringValue && stringValue.equals(payloadValue)) {
                matched.add(record);
            }
        }

        long total = matched.size();
        if (pageable.isUnpaged()) {
            return new PageImpl<>(matched, pageable, total);
        }
        int pageSize = pageable.getPageSize();
        long offset = pageable.getOffset();
        int start = (int) Math.min(offset, matched.size());
        int end = Math.min(start + pageSize, matched.size());
        return new PageImpl<>(new ArrayList<>(matched.subList(start, end)), pageable, total);
    }

    @Transactional(readOnly = true)
    public Optional<PersistedRecord> findById(Long id) {
        if (id == null) {
            return Optional.empty();
        }
        return jpaRepo.findById(id);
    }

    /**
     * Deletes a single record by primary key.
     *
     * <p>Evicts every cached read that could still expose the deleted row:
     * the per-source listing cache and both analytics caches. Evicting all
     * entries of {@code records-by-source} is deliberate — the source of the
     * deleted row is only known after a lookup, and a stale listing would keep
     * returning the record even though it is gone from the database.
     *
     * @return {@code true} when a row was deleted, {@code false} when the id
     *         was null or no such row existed (idempotent delete semantics)
     */
    @Transactional
    @Caching(evict = {
            @CacheEvict(cacheNames = "records-by-source", allEntries = true),
            @CacheEvict(cacheNames = {"analytics-stats", "analytics-sorted"}, allEntries = true)
    })
    public boolean deleteById(Long id) {
        if (id == null || !jpaRepo.existsById(id)) {
            return false;
        }
        jpaRepo.deleteById(id);
        return true;
    }

    @Transactional(readOnly = true)
    public List<PersistedRecord> findBySource(String source) {
        return jpaRepo.findBySourceOrderByIngestedAtDesc(source);
    }

    /**
     * Paged variant of {@link #findBySource(String)} — derives the
     * {@code findBySourceOrderByIngestedAtDesc(String, Pageable)} query from
     * Spring Data's derived-query rules. Use this for the paginated
     * {@code /api/v1/records/by-source} endpoint.
     *
     * <p>Cached under {@code records-by-source} with a 10-minute TTL and 10k-entry
     * cap (see {@code CacheConfig}). Caching the full list per source is the
     * right granularity: pagination is applied after the cache lookup, so a
     * page-1 hit returns instantly even under heavy traffic.
     */
    @Cacheable(cacheNames = "records-by-source", key = "#source")
    @Transactional(readOnly = true)
    public Page<PersistedRecord> findBySourcePaged(String source, Pageable pageable) {
        return jpaRepo.findBySourceOrderByIngestedAtDesc(source, pageable);
    }

    @Transactional(readOnly = true)
    public List<PersistedRecord> findByType(String type) {
        return jpaRepo.findByTypeCustom(type);
    }

    @Transactional(readOnly = true)
    public long count() {
        return jpaRepo.count();
    }

    /**
     * Count for one source, executed as a SQL {@code COUNT(*)}.
     */
    @Transactional(readOnly = true)
    public long countBySource(String source) {
        return jpaRepo.countBySource(source);
    }

    /**
     * Per-source counts as {@code [source, count]} rows, optionally filtered to
     * a single source. Never loads the records themselves.
     */
    @Transactional(readOnly = true)
    public List<Object[]> countGroupedBySource(String source) {
        return jpaRepo.countGroupedBySource(source);
    }

    /**
     * Per-type counts as {@code [type, count]} rows, optionally filtered to a
     * single source. Never loads the records themselves.
     */
    @Transactional(readOnly = true)
    public List<Object[]> countGroupedByType(String source) {
        return jpaRepo.countGroupedByType(source);
    }

    /**
     * Bounded window of the most recent records (newest first), optionally
     * filtered to a single source. The limit is enforced by SQL, so analytics
     * payload-level work (averages, custom sorting) cannot grow with table size.
     */
    @Transactional(readOnly = true)
    public List<PersistedRecord> findRecentRecords(String source, int limit) {
        int effectiveLimit = limit > 0 ? limit : DEFAULT_RECENT_RECORD_LIMIT;
        return jpaRepo.findRecentRecords(source, PageRequest.of(0, effectiveLimit));
    }

    /**
     * Finds the record previously stored for a client-supplied idempotency key.
     * Returns empty for null/blank keys so the read path is safe to call from
     * non-idempotent requests.
     */
    @Transactional(readOnly = true)
    public Optional<PersistedRecord> findBySourceAndIdempotencyKey(String source, String idempotencyKey) {
        if (source == null || source.isBlank() || idempotencyKey == null || idempotencyKey.isBlank()) {
            return Optional.empty();
        }
        return jpaRepo.findBySourceAndIdempotencyKey(source, idempotencyKey);
    }

    private PersistedRecord buildRecord(String source, String type, Map<String, Object> payload) {
        return buildRecord(source, type, payload, null, null, null, null);
    }

    private PersistedRecord buildRecord(String source, String type, Map<String, Object> payload,
                                        String correlationId, String batchId,
                                        String idempotencyKey, String contentHash) {
        PersistedRecord record = new PersistedRecord();
        record.setSource(source);
        record.setType(type);
        record.setIngestedAt(LocalDateTime.now());
        record.setPayload(Map.copyOf(payload));
        record.setCorrelationId(correlationId);
        record.setBatchId(batchId);
        record.setIdempotencyKey(idempotencyKey);
        record.setContentHash(contentHash != null ? contentHash : PayloadHasher.hash(source, type, payload));
        return record;
    }
}
