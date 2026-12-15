package com.dataops.platform.filestorage.api;

import com.dataops.platform.filestorage.service.FileExportService;
import com.dataops.platform.persistence.entity.PersistedRecord;
import com.dataops.platform.persistence.service.PersistenceService;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.asyncDispatch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

@DisplayName("FileStorageController endpoint tests")
class FileStorageControllerTest {

    private static final Sort ID_ASC = Sort.by(Sort.Direction.ASC, "id");
    private static final Instant FIXED_TS = Instant.parse("2026-01-02T03:04:05Z");
    private static final int DEFAULT_CHUNK = 500;

    private PersistenceService persistenceService;
    private FileExportService exportService;
    private MockMvc mockMvc;

    @BeforeEach
    void setUp() {
        persistenceService = mock(PersistenceService.class);
        exportService = new FileExportService(persistenceService, new ObjectMapper());
        FileStorageController controller = new FileStorageController(exportService);
        mockMvc = MockMvcBuilders.standaloneSetup(controller).build();
    }

    private PersistedRecord record(long id, double value) {
        return PersistedRecord.builder()
                .id(id)
                .source("test")
                .type("JSON")
                .payload(Map.of("value", value, "id", id))
                .ingestedAt(LocalDateTime.ofInstant(FIXED_TS, ZoneOffset.UTC))
                .build();
    }

    /**
     * Stub every page the streaming service will request for the given records
     * at the default chunk size, so the service's {@code hasNext()} loop
     * terminates on the real page count instead of reading an unstubbed page.
     */
    private void stubPages(List<PersistedRecord> all) {
        int pageNumber = 0;
        while (true) {
            int from = Math.min(pageNumber * DEFAULT_CHUNK, all.size());
            int to = Math.min(from + DEFAULT_CHUNK, all.size());
            Pageable pageable = PageRequest.of(pageNumber, DEFAULT_CHUNK, ID_ASC);
            when(persistenceService.findAllPaged(pageable))
                    .thenReturn(new PageImpl<>(all.subList(from, to), pageable, all.size()));
            if (to >= all.size()) {
                return;
            }
            pageNumber++;
        }
    }

    @Test
    @DisplayName("/export/json returns JSON content-type with attachment header")
    void exportJsonHeadersAndContent() throws Exception {
        stubPages(List.of(record(1, 1.0), record(2, 2.0)));

        MvcResult started = mockMvc.perform(get("/api/v1/storage/export/json")).andReturn();
        MvcResult result = mockMvc.perform(asyncDispatch(started)).andReturn();

        assertEquals(200, result.getResponse().getStatus());
        String contentType = result.getResponse().getContentType();
        assertNotNull(contentType);
        assertTrue(contentType.startsWith("application/json")
                        || contentType.startsWith("text/json"),
                "Expected application/json but got " + contentType);
        assertNotNull(result.getResponse().getHeader("Content-Disposition"));
        assertTrue(result.getResponse().getHeader("Content-Disposition").contains("attachment"));
        assertTrue(result.getResponse().getHeader("Content-Disposition").contains(".json"));
        byte[] body = result.getResponse().getContentAsByteArray();
        String bodyStr = new String(body, java.nio.charset.StandardCharsets.UTF_8);
        assertTrue(bodyStr.startsWith("["),
                "Expected JSON array but got: " + bodyStr.substring(0, Math.min(100, bodyStr.length())));
        assertTrue(bodyStr.contains("\"id\"") || bodyStr.contains("\"key\""),
                "Expected an id/key field in JSON body. Body: " + bodyStr.substring(0, Math.min(200, bodyStr.length())));
        verify(persistenceService, never()).findAll();
    }

    @Test
    @DisplayName("/export/csv returns CSV content-type with attachment header")
    void exportCsvHeadersAndContent() throws Exception {
        stubPages(List.of(record(1, 1.0), record(2, 2.0)));

        MvcResult started = mockMvc.perform(get("/api/v1/storage/export/csv")).andReturn();
        MvcResult result = mockMvc.perform(asyncDispatch(started)).andReturn();

        assertEquals(200, result.getResponse().getStatus());
        String contentType = result.getResponse().getContentType();
        assertNotNull(contentType);
        String primary = contentType.split(";")[0].trim();
        assertEquals("text/csv", primary, "Expected text/csv but got " + contentType);
        assertTrue(result.getResponse().getHeader("Content-Disposition").contains(".csv"));
        byte[] body = result.getResponse().getContentAsByteArray();
        String bodyStr = new String(body, java.nio.charset.StandardCharsets.UTF_8);
        assertTrue(bodyStr.contains("Source") || bodyStr.contains("ID"),
                "Expected CSV header in body. Got: <" + bodyStr + ">");
        verify(persistenceService, never()).findAll();
    }

    @Test
    @DisplayName("/export/binary streams octet-stream with valid binary payload")
    void exportBinaryHeadersAndContent() throws Exception {
        List<PersistedRecord> records = new ArrayList<>();
        for (int i = 1; i <= 3; i++) records.add(record(i, i));
        stubPages(records);

        MvcResult started = mockMvc.perform(get("/api/v1/storage/export/binary")).andReturn();
        MvcResult result = mockMvc.perform(asyncDispatch(started)).andReturn();

        assertEquals(200, result.getResponse().getStatus());
        assertEquals(MediaType.APPLICATION_OCTET_STREAM_VALUE,
                result.getResponse().getContentType());
        assertTrue(result.getResponse().getHeader("Content-Disposition").contains(".bin"));

        byte[] body = result.getResponse().getContentAsByteArray();
        assertNotNull(body);
        assertTrue(body.length > 4, "Binary body should contain at least the count prefix");

        java.io.DataInputStream din = new java.io.DataInputStream(new java.io.ByteArrayInputStream(body));
        assertEquals(3, din.readInt(), "First 4 bytes should encode the record count (3)");
        verify(persistenceService, never()).findAll();
    }

    @Test
    @DisplayName("Empty store produces empty-but-valid streaming exports for JSON, CSV and binary")
    void emptyStoreProducesValidExports() throws Exception {
        stubPages(List.of());

        MvcResult jsonStarted = mockMvc.perform(get("/api/v1/storage/export/json")).andReturn();
        MvcResult json = mockMvc.perform(asyncDispatch(jsonStarted)).andReturn();
        assertEquals(200, json.getResponse().getStatus());
        assertEquals("[]", json.getResponse().getContentAsString().replaceAll("\\s+", ""));

        MvcResult csvStarted = mockMvc.perform(get("/api/v1/storage/export/csv")).andReturn();
        MvcResult csv = mockMvc.perform(asyncDispatch(csvStarted)).andReturn();
        assertEquals(200, csv.getResponse().getStatus());
        assertEquals(1, csv.getResponse().getContentAsString().split("\\r?\\n").length,
                "empty CSV export is the header row only");

        MvcResult binStarted = mockMvc.perform(get("/api/v1/storage/export/binary")).andReturn();
        MvcResult bin = mockMvc.perform(asyncDispatch(binStarted)).andReturn();
        assertEquals(200, bin.getResponse().getStatus());
        byte[] body = bin.getResponse().getContentAsByteArray();
        assertEquals(4, body.length, "Empty binary export is exactly the 4-byte count header (0)");
        java.io.DataInputStream din = new java.io.DataInputStream(new java.io.ByteArrayInputStream(body));
        assertEquals(0, din.readInt());
        verify(persistenceService, never()).findAll();
    }

    @Test
    @DisplayName("Moderately large dataset (5000 records) streams across pages without error")
    void moderateDatasetExportsCorrectly() throws Exception {
        List<PersistedRecord> records = new ArrayList<>();
        for (int i = 1; i <= 5000; i++) records.add(record(i, i));
        stubPages(records);

        MvcResult started = mockMvc.perform(get("/api/v1/storage/export/binary")).andReturn();
        MvcResult result = mockMvc.perform(asyncDispatch(started)).andReturn();

        assertEquals(200, result.getResponse().getStatus());
        byte[] body = result.getResponse().getContentAsByteArray();
        assertEquals(5000, new java.io.DataInputStream(new java.io.ByteArrayInputStream(body)).readInt(),
                "5000-record export must encode the record count in the prefix");
        assertTrue(body.length > 100_000,
                "5000 records should produce a sizable payload; smaller would indicate a regression");
        verify(persistenceService, never()).findAll();
    }

    @Test
    @DisplayName("JSON endpoint streams multiple pages when the chunk size is small")
    void jsonEndpointStreamsMultiplePages() throws Exception {
        List<PersistedRecord> records = new ArrayList<>();
        for (int i = 0; i < 5; i++) records.add(record(i, i));
        org.springframework.test.util.ReflectionTestUtils.setField(exportService, "chunkSize", 2);

        int pageNumber = 0;
        while (true) {
            int from = Math.min(pageNumber * 2, records.size());
            int to = Math.min(from + 2, records.size());
            Pageable pageable = PageRequest.of(pageNumber, 2, ID_ASC);
            when(persistenceService.findAllPaged(pageable))
                    .thenReturn(new PageImpl<>(records.subList(from, to), pageable, records.size()));
            if (to >= records.size()) break;
            pageNumber++;
        }

        MvcResult started = mockMvc.perform(get("/api/v1/storage/export/json")).andReturn();
        MvcResult result = mockMvc.perform(asyncDispatch(started)).andReturn();

        assertEquals(200, result.getResponse().getStatus());
        com.fasterxml.jackson.databind.JsonNode array = new ObjectMapper()
                .readTree(result.getResponse().getContentAsString());
        assertEquals(5, array.size());
        verify(persistenceService, org.mockito.Mockito.times(3)).findAllPaged(any(Pageable.class));
        verify(persistenceService, never()).findAll();
    }
}
