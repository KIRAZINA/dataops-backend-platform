package com.dataops.platform.analytics.service;

import com.dataops.platform.common.model.DataRecord;
import com.dataops.platform.persistence.entity.PersistedRecord;
import com.dataops.platform.persistence.service.PersistenceService;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.cache.annotation.Cacheable;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Analytics backed by the database, which is the single source of truth.
 *
 * <p>Counts and groupings are computed by SQL aggregation queries in
 * {@link PersistenceService}; only a bounded window of recent records
 * ({@code app.analytics.max-scan-records}, default 5 000) is loaded for
 * payload-level work such as averages and custom sorting. This keeps memory
 * usage independent of the table size and means analytics survives an
 * in-memory-store clear or process restart.
 *
 * <h3>Cache invalidation</h3>
 * Both read methods are cached ({@code analytics-stats} and
 * {@code analytics-sorted}). The authoritative eviction happens on database
 * writes: {@link PersistenceService#saveViaJpa} and
 * {@link PersistenceService#saveBatchViaJpa} clear both caches, so analytics
 * reflects newly persisted records on the next call rather than after the
 * cache TTL.
 */
@Service
@RequiredArgsConstructor
public class AnalyticsService {

    private final AggregationEngine engine;
    private final PersistenceService persistenceService;

    /**
     * Upper bound on records loaded for payload-level aggregation/sorting.
     * Field-initialized so manually constructed instances (unit tests) behave
     * exactly like Spring-managed ones before {@code @Value} injection.
     */
    @Value("${app.analytics.max-scan-records:5000}")
    private int maxScanRecords = 5_000;

    /**
     * Aggregate stats computed from the database.
     *
     * <p>{@code count}, {@code groupBySource} and {@code countByType} come from
     * SQL counts/groupings over the whole (optionally source-filtered) table.
     * {@code averageByType} is computed over the bounded recent-record window,
     * because averaging a JSON payload value requires the payload itself.
     */
    @Cacheable(cacheNames = "analytics-stats", key = "#source != null ? #source : 'all'")
    public Map<String, Object> getStats(String source) {
        long total = source == null
                ? persistenceService.count()
                : persistenceService.countBySource(source);

        Map<String, Long> groupBySource = toCountMap(persistenceService.countGroupedBySource(source));
        Map<String, Long> countByType = toCountMap(persistenceService.countGroupedByType(source));
        Map<String, Double> averageByType = engine.calculateAverageByType(fetchSample(source));

        Map<String, Object> stats = new LinkedHashMap<>();
        stats.put("count", total);
        stats.put("groupBySource", groupBySource);
        stats.put("countByType", countByType);
        stats.put("averageByType", averageByType);
        return stats;
    }

    /**
     * Sorted view over the bounded recent-record window. The selected
     * {@code quicksort}/{@code mergesort}/{@code heapsort} implementation is
     * preserved via {@link AggregationEngine#sortByPayloadValue}.
     */
    @Cacheable(cacheNames = "analytics-sorted", key = "(#source != null ? #source : 'all') + '-' + #sortType")
    public List<DataRecord> getSortedData(String source, String sortType) {
        return engine.sortByPayloadValue(fetchSample(source), sortType);
    }

    /**
     * Visible for tests: override the sample window without a Spring context.
     */
    public void setMaxScanRecords(int maxScanRecords) {
        this.maxScanRecords = maxScanRecords;
    }

    private List<DataRecord> fetchSample(String source) {
        int limit = maxScanRecords > 0 ? maxScanRecords : 5_000;
        return persistenceService.findRecentRecords(source, limit).stream()
                .map(this::toDataRecord)
                .toList();
    }

    private DataRecord toDataRecord(PersistedRecord persisted) {
        LocalDateTime ingestedAt = persisted.getIngestedAt() != null
                ? persisted.getIngestedAt()
                : LocalDateTime.now();

        Map<String, Object> payload = persisted.getPayload() == null
                ? Map.of()
                : Collections.unmodifiableMap(new LinkedHashMap<>(persisted.getPayload()));

        return DataRecord.builder()
                .key(String.valueOf(persisted.getId()))
                .source(persisted.getSource())
                .type(persisted.getType())
                .payload(payload)
                .timestamp(ingestedAt.atZone(ZoneId.systemDefault()).toInstant())
                .build();
    }

    /**
     * Converts {@code [key, count]} rows from a JPQL grouping into an ordered
     * map, tolerating a null/empty result set.
     */
    private static Map<String, Long> toCountMap(List<Object[]> rows) {
        Map<String, Long> counts = new LinkedHashMap<>();
        if (rows == null) {
            return counts;
        }
        for (Object[] row : rows) {
            if (row == null || row.length < 2 || row[0] == null) {
                continue;
            }
            counts.put(String.valueOf(row[0]), ((Number) row[1]).longValue());
        }
        return counts;
    }
}
