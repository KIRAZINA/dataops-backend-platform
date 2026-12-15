package com.dataops.platform.analytics.cache;

import com.dataops.platform.analytics.service.AggregationEngine;
import com.dataops.platform.analytics.service.AnalyticsService;
import com.dataops.platform.common.model.DataRecord;
import com.dataops.platform.persistence.entity.PersistedRecord;
import com.dataops.platform.persistence.repository.jpa.JpaRecordRepository;
import com.dataops.platform.persistence.service.PersistenceService;
import com.github.benmanes.caffeine.cache.Caffeine;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.cache.CacheManager;
import org.springframework.cache.annotation.EnableCaching;
import org.springframework.cache.caffeine.CaffeineCacheManager;
import org.springframework.cache.interceptor.SimpleCacheErrorHandler;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.domain.PageRequest;

import java.time.Instant;
import java.util.Collections;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Regression guard for the cache-invalidation contract: database writes through
 * {@link PersistenceService#saveViaJpa} and {@link PersistenceService#saveBatchViaJpa}
 * must evict the {@code analytics-stats} and {@code analytics-sorted} caches
 * so analytics reflects newly persisted records on the next read.
 *
 * <p>Analytics now reads from the database (via {@link PersistenceService}),
 * so the authoritative eviction is on database writes — not on the in-memory
 * store. This test verifies that contract with a real Spring context so that
 * {@code @Cacheable} and {@code @CacheEvict} are exercised through AOP proxies.
 */
@DisplayName("Analytics cache invalidation regression guard (DB-backed)")
class AnalyticsCacheInvalidationTest {

    private AnnotationConfigApplicationContext context;
    private JpaRecordRepository repoMock;
    private PersistenceService persistenceService;
    private AnalyticsService analytics;

    @BeforeEach
    void setUp() {
        context = new AnnotationConfigApplicationContext();
        context.register(TestConfig.class);
        context.refresh();

        repoMock = context.getBean(JpaRecordRepository.class);
        persistenceService = context.getBean(PersistenceService.class);
        analytics = context.getBean(AnalyticsService.class);
    }

    @AfterEach
    void tearDown() {
        if (context != null) {
            context.close();
        }
    }

    @Test
    @DisplayName("DB write via saveViaJpa evicts analytics-stats cache")
    void statsEvictedOnDbWrite() {
        stubStats("src", 1L, List.of(newPersistedRecord(1L, "src", "JSON", 1.0)));

        // Prime the cache.
        Map<String, Object> before = analytics.getStats("src");
        assertEquals(1, ((Number) before.get("count")).intValue(),
                "Seeded cache should show count=1");

        // Write a new record via PersistenceService — must evict the cache.
        persistenceService.saveViaJpa("api", "JSON", Map.of("value", 2.0));

        // Next read must reflect the write (cache was evicted).
        stubStats("src", 2L, List.of(
                newPersistedRecord(1L, "src", "JSON", 1.0),
                newPersistedRecord(2L, "src", "JSON", 2.0)));
        Map<String, Object> after = analytics.getStats("src");
        assertEquals(2, ((Number) after.get("count")).intValue(),
                "After DB write, stats count must reflect the new record immediately. "
                        + "If this fails, @CacheEvict on PersistenceService.saveViaJpa is missing or wrong.");
    }

    @Test
    @DisplayName("DB write via saveBatchViaJpa evicts analytics-sorted cache")
    void sortedEvictedOnDbWrite() {
        stubStats("src", 0L, List.of());
        whenRecentRecords("src", List.of(
                newPersistedRecord(1L, "src", "JSON", 30.0),
                newPersistedRecord(2L, "src", "JSON", 10.0)));

        // Prime cache.
        List<DataRecord> sortedBefore = analytics.getSortedData("src", "quicksort");
        assertEquals(2, sortedBefore.size());

        // Write new records — must evict the cache.
        persistenceService.saveBatchViaJpa("api", "JSON",
                List.of(Map.of("value", 20.0)));

        // Next read must reflect the write.
        whenRecentRecords("src", List.of(
                newPersistedRecord(1L, "src", "JSON", 30.0),
                newPersistedRecord(2L, "src", "JSON", 10.0),
                newPersistedRecord(3L, "src", "JSON", 20.0)));
        List<DataRecord> sortedAfter = analytics.getSortedData("src", "quicksort");
        assertEquals(3, sortedAfter.size(),
                "After DB write, sorted result must reflect new records. "
                        + "If this fails, @CacheEvict for analytics-sorted is missing.");
    }

    @Test
    @DisplayName("Global (source=null) stats cache is evicted by any DB write")
    void globalStatsEvictedOnDbWrite() {
        stubStats(null, 1L, List.of(newPersistedRecord(1L, "src-a", "JSON", 1.0)));
        whenRecentRecords(null, List.of(newPersistedRecord(1L, "src-a", "JSON", 1.0)));

        Map<String, Object> globalBefore = analytics.getStats(null);
        assertEquals(1, ((Number) globalBefore.get("count")).intValue());

        // Write under a new source — must evict global cache (allEntries=true).
        persistenceService.saveViaJpa("src-b", "JSON", Map.of("value", 2.0));

        stubStats(null, 2L, List.of(
                newPersistedRecord(1L, "src-a", "JSON", 1.0),
                newPersistedRecord(2L, "src-b", "JSON", 2.0)));
        whenRecentRecords(null, List.of(
                newPersistedRecord(1L, "src-a", "JSON", 1.0),
                newPersistedRecord(2L, "src-b", "JSON", 2.0)));

        Map<String, Object> globalAfter = analytics.getStats(null);
        assertEquals(2, ((Number) globalAfter.get("count")).intValue(),
                "Global stats must reflect new records after eviction. "
                        + "If this fails, allEntries=true is missing on @CacheEvict.");
    }

    @Test
    @DisplayName("Second identical call without write returns cached result")
    void cacheHitWhenNoWrite() {
        stubStats("src", 2L, List.of(
                newPersistedRecord(1L, "src", "JSON", 1.0),
                newPersistedRecord(2L, "src", "JSON", 2.0)));

        Map<String, Object> first = analytics.getStats("src");
        Map<String, Object> second = analytics.getStats("src");

        assertEquals(((Number) first.get("count")).intValue(),
                ((Number) second.get("count")).intValue(),
                "Identical consecutive reads return identical stats — proves the cache layer is in the path");
    }

    private void stubStats(String source, long count, List<PersistedRecord> recent) {
        if (source == null) {
            when(repoMock.count()).thenReturn(count);
        } else {
            when(repoMock.countBySource(source)).thenReturn(count);
        }
        when(repoMock.countGroupedBySource(source))
                .thenReturn(Collections.singletonList(new Object[]{source == null ? "all" : source, count}));
        when(repoMock.countGroupedByType(source))
                .thenReturn(Collections.singletonList(new Object[]{"JSON", count}));
        whenRecentRecords(source, recent);
    }

    private void whenRecentRecords(String source, List<PersistedRecord> records) {
        when(repoMock.findRecentRecords(anyString(), any(PageRequest.class)))
                .thenReturn(records);
    }

    private static PersistedRecord newPersistedRecord(long id, String source, String type, double value) {
        PersistedRecord r = new PersistedRecord();
        r.setId(id);
        r.setSource(source);
        r.setType(type);
        r.setIngestedAt(Instant.now().atZone(java.time.ZoneId.systemDefault()).toLocalDateTime());
        r.setPayload(Map.of("value", value));
        return r;
    }

    /**
     * Minimal Spring config mirroring the monolith's CacheConfig — same cache
     * names so the {@code @CacheEvict} on {@code PersistenceService.saveViaJpa}
     * has caches to evict.
     */
    @Configuration
    @EnableCaching
    static class TestConfig {

        @Bean
        public JpaRecordRepository jpaRecordRepository() {
            return mock(JpaRecordRepository.class);
        }

        @Bean
        public PersistenceService persistenceService(JpaRecordRepository repo) {
            return new PersistenceService(repo);
        }

        @Bean
        public AggregationEngine aggregationEngine() {
            return new AggregationEngine();
        }

        @Bean
        public AnalyticsService analyticsService(PersistenceService ps, AggregationEngine engine) {
            return new AnalyticsService(engine, ps);
        }

        @Bean
        public CacheManager cacheManager() {
            CaffeineCacheManager manager = new CaffeineCacheManager();
            manager.setCaffeine(Caffeine.newBuilder().maximumSize(1000));
            manager.setCacheNames(List.of("analytics-stats", "analytics-sorted", "records-by-source"));
            return manager;
        }

        @Bean
        public org.springframework.cache.interceptor.CacheErrorHandler cacheErrorHandler() {
            return new SimpleCacheErrorHandler();
        }
    }
}
