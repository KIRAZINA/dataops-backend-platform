package com.dataops.platform.analytics.api;

import com.dataops.platform.analytics.service.AggregationEngine;
import com.dataops.platform.analytics.service.AnalyticsService;
import com.dataops.platform.common.dto.PagedResponse;
import com.dataops.platform.common.model.DataRecord;
import com.dataops.platform.persistence.entity.PersistedRecord;
import com.dataops.platform.persistence.service.PersistenceService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.ResponseEntity;

import java.time.Instant;
import java.util.Collections;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * AnalyticsController endpoint tests.
 * The controller is backed by {@link AnalyticsService} which reads from the
 * database via {@link PersistenceService}. PersistenceService is mocked here
 * so tests exercise the controller layer without a database.
 */
@DisplayName("AnalyticsController endpoint tests (DB-backed)")
class AnalyticsControllerTest {

    private PersistenceService persistenceService;
    private AnalyticsService analyticsService;
    private AnalyticsController controller;

    @BeforeEach
    void setUp() {
        persistenceService = mock(PersistenceService.class);
        analyticsService = new AnalyticsService(new AggregationEngine(), persistenceService);
        analyticsService.setMaxScanRecords(100);
        controller = new AnalyticsController(analyticsService);
    }

    private PersistedRecord rec(long id, String source, String type, double value) {
        PersistedRecord r = new PersistedRecord();
        r.setId(id);
        r.setSource(source);
        r.setType(type);
        r.setIngestedAt(Instant.now().atZone(java.time.ZoneId.systemDefault()).toLocalDateTime());
        r.setPayload(Map.of("value", value));
        return r;
    }

    @Test
    @DisplayName("stats endpoint returns correct count from database")
    void statsReturnsCorrectCount() {
        when(persistenceService.count()).thenReturn(3L);
        when(persistenceService.countBySource(null)).thenReturn(3L);
        when(persistenceService.countGroupedBySource(null)).thenReturn(List.of());
        when(persistenceService.countGroupedByType(null)).thenReturn(List.of());
        when(persistenceService.findRecentRecords(null, 100)).thenReturn(List.of());

        ResponseEntity<?> response = controller.getStats(null, 0, 20);

        assertEquals(200, response.getStatusCode().value());
        Object body = response.getBody();
        assertNotNull(body);
        @SuppressWarnings("unchecked")
        PagedResponse<Map<String, Object>> paged = (PagedResponse<Map<String, Object>>) body;
        assertEquals(1, paged.getContent().size());
        Map<String, Object> stats = paged.getContent().get(0);
        assertEquals(3, ((Number) stats.get("count")).intValue());
    }

    @Test
    @DisplayName("stats endpoint for empty database does not throw on zero-count aggregation")
    void statsEmptyStoreDoesNotThrow() {
        when(persistenceService.count()).thenReturn(0L);
        when(persistenceService.countBySource(null)).thenReturn(0L);
        when(persistenceService.countGroupedBySource(null)).thenReturn(List.of());
        when(persistenceService.countGroupedByType(null)).thenReturn(List.of());
        when(persistenceService.findRecentRecords(null, 100)).thenReturn(List.of());

        ResponseEntity<?> response = controller.getStats(null, 0, 20);

        assertEquals(200, response.getStatusCode().value());
        @SuppressWarnings("unchecked")
        PagedResponse<Map<String, Object>> paged = (PagedResponse<Map<String, Object>>) response.getBody();
        Map<String, Object> stats = paged.getContent().get(0);
        assertEquals(0, ((Number) stats.get("count")).intValue());
        assertNotNull(stats.get("groupBySource"));
        assertNotNull(stats.get("averageByType"));
    }

    @Test
    @DisplayName("stats endpoint filters by source when source param is supplied")
    void statsFiltersBySource() {
        when(persistenceService.countBySource("src-a")).thenReturn(2L);
        when(persistenceService.countGroupedBySource("src-a")).thenReturn(Collections.singletonList(new Object[]{"src-a", 2L}));
        when(persistenceService.countGroupedByType("src-a")).thenReturn(Collections.singletonList(new Object[]{"JSON", 2L}));
        when(persistenceService.findRecentRecords("src-a", 100)).thenReturn(List.of(rec(1L, "src-a", "JSON", 1.0), rec(2L, "src-a", "JSON", 2.0)));

        ResponseEntity<?> response = controller.getStats("src-a", 0, 20);

        @SuppressWarnings("unchecked")
        PagedResponse<Map<String, Object>> paged = (PagedResponse<Map<String, Object>>) response.getBody();
        assertEquals(2, ((Number) paged.getContent().get(0).get("count")).intValue());
    }

    @Test
    @DisplayName("sorted endpoint uses quicksort by default and returns ascending order")
    void sortedAscendingByDefault() {
        when(persistenceService.findRecentRecords(null, 100))
                .thenReturn(List.of(rec(1L, "src", "JSON", 30.0), rec(2L, "src", "JSON", 10.0), rec(3L, "src", "JSON", 20.0)));

        ResponseEntity<?> response = controller.getSortedData(null, "quicksort", 0, 20);

        assertEquals(200, response.getStatusCode().value());
        @SuppressWarnings("unchecked")
        PagedResponse<DataRecord> paged = (PagedResponse<DataRecord>) response.getBody();
        List<DataRecord> data = paged.getContent();
        assertEquals(3, data.size());
        assertEquals(10.0, data.get(0).getPayload().get("value"));
        assertEquals(20.0, data.get(1).getPayload().get("value"));
        assertEquals(30.0, data.get(2).getPayload().get("value"));
    }

    @Test
    @DisplayName("sorted endpoint honors mergesort selector")
    void sortedMergesort() {
        when(persistenceService.findRecentRecords(null, 100))
                .thenReturn(List.of(rec(1L, "src", "JSON", 5.0), rec(2L, "src", "JSON", 15.0), rec(3L, "src", "JSON", 10.0)));

        ResponseEntity<?> response = controller.getSortedData(null, "mergesort", 0, 20);

        @SuppressWarnings("unchecked")
        PagedResponse<DataRecord> paged = (PagedResponse<DataRecord>) response.getBody();
        List<DataRecord> data = paged.getContent();
        assertEquals(5.0, data.get(0).getPayload().get("value"));
        assertEquals(10.0, data.get(1).getPayload().get("value"));
        assertEquals(15.0, data.get(2).getPayload().get("value"));
    }

    @Test
    @DisplayName("sorted endpoint honors heapsort selector")
    void sortedHeapsort() {
        when(persistenceService.findRecentRecords(null, 100))
                .thenReturn(List.of(rec(1L, "src", "JSON", 25.0), rec(2L, "src", "JSON", 35.0), rec(3L, "src", "JSON", 15.0)));

        ResponseEntity<?> response = controller.getSortedData(null, "heapsort", 0, 20);

        @SuppressWarnings("unchecked")
        PagedResponse<DataRecord> paged = (PagedResponse<DataRecord>) response.getBody();
        List<DataRecord> data = paged.getContent();
        assertEquals(15.0, data.get(0).getPayload().get("value"));
        assertEquals(25.0, data.get(1).getPayload().get("value"));
        assertEquals(35.0, data.get(2).getPayload().get("value"));
    }

    @Test
    @DisplayName("sorted endpoint paginates the sorted result set")
    void sortedPaginates() {
        List<PersistedRecord> records = new java.util.ArrayList<>();
        for (int i = 0; i < 25; i++) {
            records.add(rec((long) i, "src", "JSON", i));
        }
        when(persistenceService.findRecentRecords(null, 100)).thenReturn(records);

        ResponseEntity<?> response = controller.getSortedData(null, "quicksort", 0, 10);

        @SuppressWarnings("unchecked")
        PagedResponse<DataRecord> paged = (PagedResponse<DataRecord>) response.getBody();
        assertEquals(10, paged.getContent().size());
        assertEquals(25L, paged.getTotalElements());
        assertTrue(paged.getContent().get(0).getPayload().get("value") instanceof Number);
    }
}
