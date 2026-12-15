package com.dataops.platform.persistence.service;

import com.dataops.platform.persistence.entity.PersistedRecord;
import com.dataops.platform.persistence.repository.jpa.JpaRecordRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.cache.annotation.CacheEvict;
import org.springframework.cache.annotation.Cacheable;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;
import org.springframework.data.jpa.domain.Specification;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;

@Service
@RequiredArgsConstructor
public class PersistenceService {

    private final JpaRecordRepository jpaRepo;

    @Transactional
    @CacheEvict(cacheNames = "records-by-source", key = "#source")
    public PersistedRecord saveViaJpa(String source, String type, Map<String, Object> payload) {
        PersistedRecord record = buildRecord(source, type, payload);
        return jpaRepo.save(record);
    }

    @Transactional
    @CacheEvict(cacheNames = "records-by-source", key = "#source")
    public List<PersistedRecord> saveBatchViaJpa(String source, String type, List<Map<String, Object>> payloads) {
        List<PersistedRecord> persistedRecords = new ArrayList<>(payloads.size());
        for (Map<String, Object> payload : payloads) {
            persistedRecords.add(buildRecord(source, type, payload));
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

    @Transactional(readOnly = true)
    public Optional<PersistedRecord> findById(Long id) {
        if (id == null) {
            return Optional.empty();
        }
        return jpaRepo.findById(id);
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

    private PersistedRecord buildRecord(String source, String type, Map<String, Object> payload) {
        return PersistedRecord.builder()
                .source(source)
                .type(type)
                .ingestedAt(LocalDateTime.now())
                .payload(Map.copyOf(payload))
                .build();
    }
}
