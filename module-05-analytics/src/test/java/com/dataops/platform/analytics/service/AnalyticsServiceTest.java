package com.dataops.platform.analytics.service;

import com.dataops.platform.common.model.DataRecord;
import com.dataops.platform.persistence.entity.PersistedRecord;
import com.dataops.platform.persistence.service.PersistenceService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.Collections;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/**
 * Unit tests for AnalyticsService.
 * Analytics is backed by {@link PersistenceService} (database source of truth);
 * PersistenceService is mocked here so tests exercise the service layer
 * without a database.
 */
@DisplayName("AnalyticsService Tests (DB-backed)")
class AnalyticsServiceTest {

    private AggregationEngine aggregationEngine;
    private PersistenceService persistenceService;
    private AnalyticsService analyticsService;

    @BeforeEach
    void setUp() {
        aggregationEngine = new AggregationEngine();
        persistenceService = mock(PersistenceService.class);
        analyticsService = new AnalyticsService(aggregationEngine, persistenceService);
        // Override the scan window for deterministic tests.
        analyticsService.setMaxScanRecords(100);
    }

    @Test
    @DisplayName("Should calculate statistics from PersistenceService")
    void testGetStats() {
        when(persistenceService.count()).thenReturn(5L);
        when(persistenceService.countBySource("test-source")).thenReturn(5L);
        when(persistenceService.countGroupedBySource("test-source"))
                .thenReturn(Collections.singletonList(new Object[]{"test-source", 5L}));
        when(persistenceService.countGroupedByType("test-source"))
                .thenReturn(Collections.singletonList(new Object[]{"JSON", 5L}));
        when(persistenceService.findRecentRecords("test-source", 100))
                .thenReturn(List.of());

        Map<String, Object> stats = analyticsService.getStats("test-source");

        assertNotNull(stats);
        assertEquals(5L, stats.get("count"));
        assertNotNull(stats.get("groupBySource"));
        assertNotNull(stats.get("countByType"));
        assertNotNull(stats.get("averageByType"));
    }

    @Test
    @DisplayName("Should return stats with count zero for empty database")
    void testGetStatsEmptyRecords() {
        when(persistenceService.count()).thenReturn(0L);
        when(persistenceService.countBySource(null)).thenReturn(0L);
        when(persistenceService.countGroupedBySource(null)).thenReturn(List.of());
        when(persistenceService.countGroupedByType(null)).thenReturn(List.of());
        when(persistenceService.findRecentRecords(null, 100)).thenReturn(List.of());

        Map<String, Object> stats = analyticsService.getStats(null);

        assertNotNull(stats);
        assertEquals(0L, stats.get("count"));
    }

    @Test
    @DisplayName("Should compute averageByType over bounded sample window")
    void testGetStatsWithNumericPayload() {
        when(persistenceService.count()).thenReturn(3L);
        when(persistenceService.countBySource("numeric")).thenReturn(3L);
        when(persistenceService.countGroupedBySource("numeric"))
                .thenReturn(Collections.singletonList(new Object[]{"numeric", 3L}));
        when(persistenceService.countGroupedByType("numeric"))
                .thenReturn(Collections.singletonList(new Object[]{"NUMERIC", 3L}));
        when(persistenceService.findRecentRecords("numeric", 100))
                .thenReturn(persistedRecords(List.of(10.5, 20.0, 15.7)));

        Map<String, Object> stats = analyticsService.getStats("numeric");

        assertNotNull(stats);
        assertEquals(3L, stats.get("count"));
        Map<String, Double> averages = (Map<String, Double>) stats.get("averageByType");
        assertNotNull(averages);
        assertEquals(15.4, averages.get("NUMERIC"), 0.001);
    }

    @Test
    @DisplayName("Should handle records with non-numeric values gracefully")
    void testGetStatsWithNonNumericPayload() {
        when(persistenceService.count()).thenReturn(2L);
        when(persistenceService.countBySource("text")).thenReturn(2L);
        when(persistenceService.countGroupedBySource("text"))
                .thenReturn(Collections.singletonList(new Object[]{"text", 2L}));
        when(persistenceService.countGroupedByType("text"))
                .thenReturn(Collections.singletonList(new Object[]{"TEXT", 2L}));
        when(persistenceService.findRecentRecords("text", 100))
                .thenReturn(persistedRecordsNonNumeric());

        Map<String, Object> stats = analyticsService.getStats("text");

        assertNotNull(stats);
        assertEquals(2L, stats.get("count"));
    }

    @Test
    @DisplayName("Should sort records using specified algorithm from DB sample")
    void testGetSortedData() {
        when(persistenceService.findRecentRecords("test", 100))
                .thenReturn(persistedRecords(List.of(30.0, 10.0, 20.0)));

        List<DataRecord> sorted = analyticsService.getSortedData("test", "quicksort");

        assertNotNull(sorted);
        assertEquals(3, sorted.size());
        assertEquals(10.0, sorted.get(0).getPayload().get("value"));
        assertEquals(20.0, sorted.get(1).getPayload().get("value"));
        assertEquals(30.0, sorted.get(2).getPayload().get("value"));
    }

    @Test
    @DisplayName("Should sort using mergesort algorithm")
    void testGetSortedDataMergesort() {
        when(persistenceService.findRecentRecords("test", 100))
                .thenReturn(persistedRecords(List.of(15.0, 5.0, 10.0)));

        List<DataRecord> sorted = analyticsService.getSortedData("test", "mergesort");

        assertNotNull(sorted);
        assertEquals(5.0, sorted.get(0).getPayload().get("value"));
        assertEquals(10.0, sorted.get(1).getPayload().get("value"));
        assertEquals(15.0, sorted.get(2).getPayload().get("value"));
    }

    @Test
    @DisplayName("Should sort using heapsort algorithm")
    void testGetSortedDataHeapsort() {
        when(persistenceService.findRecentRecords("test", 100))
                .thenReturn(persistedRecords(List.of(25.0, 35.0, 15.0)));

        List<DataRecord> sorted = analyticsService.getSortedData("test", "heapsort");

        assertNotNull(sorted);
        assertEquals(15.0, sorted.get(0).getPayload().get("value"));
        assertEquals(25.0, sorted.get(1).getPayload().get("value"));
        assertEquals(35.0, sorted.get(2).getPayload().get("value"));
    }

    @Test
    @DisplayName("Should handle empty database in sort")
    void testGetSortedDataEmpty() {
        when(persistenceService.findRecentRecords("test", 100)).thenReturn(List.of());

        List<DataRecord> sorted = analyticsService.getSortedData("test", "quicksort");

        assertNotNull(sorted);
        assertTrue(sorted.isEmpty());
    }

    @Test
    @DisplayName("Should handle source=null in stats")
    void testGetStatsNullSource() {
        when(persistenceService.count()).thenReturn(3L);
        when(persistenceService.countBySource(null)).thenReturn(3L);
        when(persistenceService.countGroupedBySource(null)).thenReturn(List.of());
        when(persistenceService.countGroupedByType(null)).thenReturn(List.of());
        when(persistenceService.findRecentRecords(null, 100)).thenReturn(List.of());

        Map<String, Object> stats = analyticsService.getStats(null);

        assertNotNull(stats);
        assertEquals(3L, stats.get("count"));
    }

    @Test
    @DisplayName("Should respect maxScanRecords bound when fetching sample")
    void testMaxScanRecordsBound() {
        when(persistenceService.count()).thenReturn(0L);
        when(persistenceService.countBySource(null)).thenReturn(0L);
        when(persistenceService.countGroupedBySource(null)).thenReturn(List.of());
        when(persistenceService.countGroupedByType(null)).thenReturn(List.of());
        when(persistenceService.findRecentRecords(null, 100)).thenReturn(List.of());

        analyticsService.getStats(null);

        verify(persistenceService).findRecentRecords(null, 100);
    }

    private List<PersistedRecord> persistedRecords(List<Double> values) {
        List<PersistedRecord> records = new java.util.ArrayList<>();
        int i = 0;
        for (double value : values) {
            PersistedRecord r = new PersistedRecord();
            r.setId((long) (++i));
            r.setSource("test-source");
            r.setType("NUMERIC");
            r.setIngestedAt(java.time.LocalDateTime.now());
            r.setPayload(Map.of("value", value, "id", i));
            records.add(r);
        }
        return records;
    }

    private List<PersistedRecord> persistedRecordsNonNumeric() {
        List<PersistedRecord> records = new java.util.ArrayList<>();
        for (int i = 0; i < 2; i++) {
            PersistedRecord r = new PersistedRecord();
            r.setId((long) (i + 1));
            r.setSource("text");
            r.setType("TEXT");
            r.setIngestedAt(java.time.LocalDateTime.now());
            r.setPayload(Map.of("text", "hello"));
            records.add(r);
        }
        return records;
    }
}
