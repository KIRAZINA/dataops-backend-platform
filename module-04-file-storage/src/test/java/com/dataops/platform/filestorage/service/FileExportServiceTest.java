package com.dataops.platform.filestorage.service;

import com.dataops.platform.persistence.entity.PersistedRecord;
import com.dataops.platform.persistence.service.PersistenceService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.SneakyThrows;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.servlet.mvc.method.annotation.StreamingResponseBody;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Unit tests for {@link FileExportService}.
 *
 * <p>Complements the format assertions with the regression guard for the OOM
 * fix: every export must read through {@code findAllPaged(...)} page by page
 * and must never call {@code findAll()}.
 */
@DisplayName("FileExportService Tests")
@ExtendWith(MockitoExtension.class)
class FileExportServiceTest {

    private static final Sort ID_ASC = Sort.by(Sort.Direction.ASC, "id");
    private static final Instant FIXED_TS = Instant.parse("2026-01-02T03:04:05Z");

    @Mock
    private PersistenceService persistenceService;

    private FileExportService exportService;

    @BeforeEach
    void setUp() {
        exportService = new FileExportService(persistenceService, new ObjectMapper());
    }

    // ---------- JSON ----------

    @Test
    @DisplayName("Should export records as JSON with proper formatting")
    @SneakyThrows
    void testExportAsJson() {
        List<PersistedRecord> records = createTestRecords(3);
        stubPages(records, 500);

        ResponseEntity<StreamingResponseBody> response = exportService.exportAsJson();

        assertNotNull(response.getBody());
        assertTrue(response.getHeaders().getContentDisposition().getFilename().contains("dataops_"));
        assertEquals(MediaType.APPLICATION_JSON, response.getHeaders().getContentType());

        String jsonContent = toString(response.getBody());
        assertTrue(jsonContent.startsWith("["));
        assertTrue(jsonContent.contains("\"id\""));
        assertTrue(jsonContent.contains("\"source\""));
        assertTrue(jsonContent.contains("\"type\""));
    }

    @Test
    @DisplayName("Should export empty database as a valid empty JSON array")
    @SneakyThrows
    void testExportAsJsonEmpty() {
        stubPages(List.of(), 500);

        ResponseEntity<StreamingResponseBody> response = exportService.exportAsJson();

        assertNotNull(response.getBody());
        assertEquals("[]", toString(response.getBody()).replaceAll("\\s+", ""));
        verify(persistenceService, never()).findAll();
    }

    @Test
    @DisplayName("JSON export reads three pages when chunkSize=2 and 5 records exist")
    @SneakyThrows
    void jsonExportStreamsAcrossPages() {
        List<PersistedRecord> records = createTestRecords(5);
        stubPages(records, 2);
        ReflectionTestUtils.setField(exportService, "chunkSize", 2);

        String json = toString(exportService.exportAsJson().getBody());

        JsonNode array = new ObjectMapper().readTree(json);
        assertTrue(array.isArray(), "JSON export must be an array");
        assertEquals(5, array.size());
        for (int i = 0; i < 5; i++) {
            assertEquals(String.valueOf(i), array.get(i).get("id").asText(),
                    "records must be emitted in id ASC order");
        }
        assertPagedReads(3);
        verify(persistenceService, never()).findAll();
    }

    // ---------- CSV ----------

    @Test
    @DisplayName("Should export records as CSV with proper escaping")
    @SneakyThrows
    void testExportAsCsv() {
        List<PersistedRecord> records = createTestRecords(3);
        stubPages(records, 500);

        ResponseEntity<StreamingResponseBody> response = exportService.exportAsCsv();

        assertNotNull(response.getBody());
        assertTrue(response.getHeaders().getContentDisposition().getFilename().contains("dataops_"));
        assertEquals("text", response.getHeaders().getContentType().getType());
        assertEquals("csv", response.getHeaders().getContentType().getSubtype());
        assertEquals(StandardCharsets.UTF_8, response.getHeaders().getContentType().getCharset());

        String csvContent = toString(response.getBody());
        String[] lines = csvContent.split("\\r?\\n");

        assertTrue(lines.length >= 3);
        assertTrue(lines[0].contains("ID"));
        assertTrue(lines[0].contains("Source"));
        assertTrue(lines[0].contains("Type"));
        assertTrue(lines[0].contains("Payload"));
    }

    @Test
    @DisplayName("CSV export reads three pages when chunkSize=2 and 5 records exist")
    @SneakyThrows
    void csvExportStreamsAcrossPages() {
        List<PersistedRecord> records = createTestRecords(5);
        stubPages(records, 2);
        ReflectionTestUtils.setField(exportService, "chunkSize", 2);

        String csvContent = toString(exportService.exportAsCsv().getBody());
        String[] lines = csvContent.split("\\r?\\n");

        assertEquals(6, lines.length, "header + 5 rows");
        assertEquals("ID,Source,Type,Timestamp,Payload", lines[0]);
        for (int i = 0; i < 5; i++) {
            assertTrue(lines[i + 1].startsWith(i + ","),
                    "row " + i + " must be record " + i + " but was: " + lines[i + 1]);
        }
        assertPagedReads(3);
        verify(persistenceService, never()).findAll();
    }

    @Test
    @DisplayName("Should export CSV with proper JSON payload serialization")
    @SneakyThrows
    void testExportAsCsvPayloadSerialization() {
        Map<String, Object> complexPayload = Map.of(
                "name", "test-record",
                "value", 42,
                "nested", Map.of("key", "value"),
                "array", List.of(1, 2, 3)
        );

        stubPages(List.of(record(1L, "test-source", complexPayload)), 500);

        ResponseEntity<StreamingResponseBody> response = exportService.exportAsCsv();

        assertNotNull(response.getBody());
        String csvContent = toString(response.getBody());
        assertTrue(csvContent.contains("test-record"));
        assertTrue(csvContent.contains("nested"));
        assertTrue(csvContent.contains("array"));
    }

    @Test
    @DisplayName("Should handle CSV export with special characters")
    @SneakyThrows
    void testExportAsCsvSpecialCharacters() {
        Map<String, Object> payload = Map.of(
                "text", "value with, comma and \"quotes\"",
                "newline_test", "line1\nline2"
        );

        stubPages(List.of(record(1L, "test", payload)), 500);

        ResponseEntity<StreamingResponseBody> response = exportService.exportAsCsv();

        assertNotNull(response.getBody());
        String csvContent = toString(response.getBody());
        assertFalse(csvContent.isEmpty());
        assertTrue(csvContent.contains("test"));
    }

    @Test
    @DisplayName("Should export empty database as CSV with only the header row")
    @SneakyThrows
    void testExportAsCsvEmpty() {
        stubPages(List.of(), 500);

        ResponseEntity<StreamingResponseBody> response = exportService.exportAsCsv();

        assertNotNull(response.getBody());
        String[] lines = toString(response.getBody()).split("\\r?\\n");

        assertEquals(1, lines.length);
        assertTrue(lines[0].contains("ID"));
        verify(persistenceService, never()).findAll();
    }

    @Test
    @DisplayName("Should export with correct charset UTF-8")
    @SneakyThrows
    void testExportAsCsvCharset() {
        stubPages(List.of(record(1L, "utf8-test", Map.of("text", "Cafe"))), 500);

        ResponseEntity<StreamingResponseBody> response = exportService.exportAsCsv();

        assertNotNull(response.getBody());
        String csvContent = toString(response.getBody());
        assertTrue(csvContent.contains("utf8-test"));
    }

    // ---------- binary ----------

    @Test
    @DisplayName("Should export records as binary using BinaryRecordSerializer")
    @SneakyThrows
    void testExportAsBinary() {
        List<PersistedRecord> records = createTestRecords(3);
        stubPages(records, 500);

        ResponseEntity<StreamingResponseBody> response = exportService.exportAsBinary();

        assertNotNull(response.getBody());
        assertEquals(MediaType.APPLICATION_OCTET_STREAM, response.getHeaders().getContentType());
        assertTrue(response.getHeaders().getContentDisposition().getFilename().contains("dataops_"));
        assertTrue(response.getHeaders().getContentDisposition().getFilename().endsWith(".bin"));

        byte[] bytes = toBytes(response.getBody());
        assertTrue(bytes.length > 4, "Binary body must contain at least the count plus encoded frames");

        DataInputStream din = new DataInputStream(new ByteArrayInputStream(bytes));
        assertEquals(3, din.readInt(), "first 4 bytes are the record count");
        assertEquals(0L, readBinaryRecord(din).id());
        assertEquals(1L, readBinaryRecord(din).id());
        assertEquals(2L, readBinaryRecord(din).id());
        assertEquals(-1, din.read(), "no trailing bytes after the last frame");
        verify(persistenceService, never()).findAll();
    }

    @Test
    @DisplayName("Binary export reads three pages when chunkSize=2 and 5 records exist")
    @SneakyThrows
    void binaryExportStreamsAcrossPages() {
        List<PersistedRecord> records = createTestRecords(5);
        stubPages(records, 2);
        ReflectionTestUtils.setField(exportService, "chunkSize", 2);

        byte[] bytes = toBytes(exportService.exportAsBinary().getBody());
        DataInputStream din = new DataInputStream(new ByteArrayInputStream(bytes));

        assertEquals(5, din.readInt(), "count prefix must reflect totalElements");
        for (int i = 0; i < 5; i++) {
            BinaryRecordSerializer.BinaryRecord decoded = readBinaryRecord(din);
            assertEquals(i, decoded.id());
            assertEquals("test-source-" + i, decoded.source());
        }
        assertEquals(-1, din.read(), "no trailing bytes after the last frame");

        assertPagedReads(3);
        verify(persistenceService, never()).findAll();
    }

    @Test
    @DisplayName("Should export empty database as a valid empty binary stream")
    @SneakyThrows
    void testExportAsBinaryEmpty() {
        stubPages(List.of(), 500);

        byte[] bytes = toBytes(exportService.exportAsBinary().getBody());

        assertEquals(4, bytes.length, "empty binary export is exactly the count header");
        DataInputStream din = new DataInputStream(new ByteArrayInputStream(bytes));
        assertEquals(0, din.readInt());
        assertEquals(-1, din.read());
        verify(persistenceService, never()).findAll();
    }

    // ---------- paging equivalence ----------

    @Test
    @DisplayName("Multi-page output is structurally identical to single-page output in every format")
    @SneakyThrows
    void multiPageOutputMatchesSinglePageOutput() {
        List<PersistedRecord> records = createTestRecords(5);
        stubPages(records, 2);
        stubPages(records, 100);

        ReflectionTestUtils.setField(exportService, "chunkSize", 2);
        String jsonPaged = toString(exportService.exportAsJson().getBody());
        String csvPaged = toString(exportService.exportAsCsv().getBody());
        byte[] binaryPaged = toBytes(exportService.exportAsBinary().getBody());

        ReflectionTestUtils.setField(exportService, "chunkSize", 100);
        String jsonSingle = toString(exportService.exportAsJson().getBody());
        String csvSingle = toString(exportService.exportAsCsv().getBody());
        byte[] binarySingle = toBytes(exportService.exportAsBinary().getBody());

        ObjectMapper mapper = new ObjectMapper();
        assertEquals(mapper.readTree(jsonSingle), mapper.readTree(jsonPaged),
                "chunking must not change the JSON document");
        assertEquals(csvSingle, csvPaged, "chunking must not change CSV bytes");
        assertArrayEquals(binarySingle, binaryPaged, "chunking must not change binary frames");
        verify(persistenceService, never()).findAll();
    }

    // ---------- failure propagation ----------

    @Test
    @DisplayName("Storage failures propagate when the stream body is written")
    void testExportJsonFailurePropagation() {
        when(persistenceService.findAllPaged(any(Pageable.class)))
                .thenThrow(new IllegalStateException("Storage service error"));

        ResponseEntity<StreamingResponseBody> response = exportService.exportAsJson();

        assertThrows(IllegalStateException.class, () -> toString(response.getBody()));
    }

    // ---------- helpers ----------

    private void assertPagedReads(int expectedCalls) {
        ArgumentCaptor<Pageable> captor = ArgumentCaptor.forClass(Pageable.class);
        verify(persistenceService, times(expectedCalls)).findAllPaged(captor.capture());
        List<Integer> pageNumbers = captor.getAllValues().stream()
                .map(Pageable::getPageNumber)
                .toList();
        List<Integer> expected = new ArrayList<>();
        for (int i = 0; i < expectedCalls; i++) {
            expected.add(i);
        }
        assertEquals(expected, pageNumbers, "pages must be read in order starting at 0");
        assertTrue(captor.getAllValues().stream().allMatch(FileExportServiceTest::sortedByIdAsc),
                "every page read must be ordered by id ASC");
    }

    private static boolean sortedByIdAsc(Pageable pageable) {
        Sort.Order idOrder = pageable.getSort().getOrderFor("id");
        return idOrder != null && idOrder.getDirection() == Sort.Direction.ASC;
    }

    private void stubPages(List<PersistedRecord> all, int chunkSize) {
        int pageNumber = 0;
        while (true) {
            int from = Math.min(pageNumber * chunkSize, all.size());
            int to = Math.min(from + chunkSize, all.size());
            Pageable pageable = PageRequest.of(pageNumber, chunkSize, ID_ASC);
            when(persistenceService.findAllPaged(pageable))
                    .thenReturn(new PageImpl<>(all.subList(from, to), pageable, all.size()));
            if (to >= all.size()) {
                return;
            }
            pageNumber++;
        }
    }

    private PersistedRecord record(long id, String source, Map<String, Object> payload) {
        return PersistedRecord.builder()
                .id(id)
                .source(source)
                .type("JSON")
                .payload(payload)
                .ingestedAt(LocalDateTime.ofInstant(FIXED_TS, ZoneOffset.UTC))
                .build();
    }

    private List<PersistedRecord> createTestRecords(int count) {
        List<PersistedRecord> records = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            records.add(record(i, "test-source-" + i,
                    Map.of("index", i, "name", "record-" + i)));
        }
        return records;
    }

    @SneakyThrows
    private BinaryRecordSerializer.BinaryRecord readBinaryRecord(DataInputStream din) {
        int frameLength = din.readInt();
        byte[] frame = new byte[frameLength];
        din.readFully(frame);
        return BinaryRecordSerializer.readRecord(new DataInputStream(new ByteArrayInputStream(frame)));
    }

    private byte[] toBytes(StreamingResponseBody body) throws Exception {
        try (ByteArrayOutputStream baos = new ByteArrayOutputStream()) {
            body.writeTo(baos);
            return baos.toByteArray();
        }
    }

    private String toString(StreamingResponseBody body) throws Exception {
        return new String(toBytes(body), StandardCharsets.UTF_8);
    }
}
