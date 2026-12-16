package com.dataops.platform.inmemory.api;

import com.dataops.platform.common.exception.RecordValidationException;
import com.dataops.platform.common.exception.ValidationIssue;
import com.dataops.platform.common.model.DataRecord;
import com.dataops.platform.inmemory.service.BatchIngestionResult;
import com.dataops.platform.inmemory.service.IngestionResult;
import com.dataops.platform.inmemory.service.IngestionService;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.dataformat.xml.XmlMapper;
import io.swagger.v3.oas.annotations.OpenAPIDefinition;
import io.swagger.v3.oas.annotations.info.Info;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Size;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.csv.CSVFormat;
import org.apache.commons.csv.CSVParser;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

@Slf4j
@Validated
@RestController
@RequestMapping("/api/v1/ingest")
@OpenAPIDefinition(info = @Info(title = "DataOps In-Memory Engine", version = "1.0"))
@RequiredArgsConstructor
public class IngestController {

    private final IngestionService ingestionService;
    private final ObjectMapper objectMapper;
    private final XmlMapper xmlMapper;

    private static final String SOURCE_HEADER = "X-Source";
    private static final String IDEMPOTENCY_HEADER = "Idempotency-Key";
    private static final String REPLAY_HEADER = "X-Idempotent-Replay";
    private static final String DEFAULT_SOURCE = "api";
    private static final int MAX_SOURCE_LENGTH = 255;
    private static final int MAX_IDEMPOTENCY_KEY_LENGTH = 128;

    @PostMapping(value = "/json", consumes = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<?> ingestJson(
            @Valid @RequestBody Map<String, Object> payload,
            @RequestHeader(value = SOURCE_HEADER, required = false, defaultValue = DEFAULT_SOURCE)
            @Size(max = MAX_SOURCE_LENGTH) String source,
            @RequestHeader(value = IDEMPOTENCY_HEADER, required = false)
            @Size(max = MAX_IDEMPOTENCY_KEY_LENGTH) String idempotencyKey) {

        String effectiveSource = normalizeSource(source, DEFAULT_SOURCE);
        log.info("Received JSON ingestion request from source={} idempotent={}",
                effectiveSource, idempotencyKey != null && !idempotencyKey.isBlank());

        IngestionResult result = ingestionService.ingest(effectiveSource, "JSON", payload,
                normalizeIdempotencyKey(idempotencyKey), null);
        log.info("JSON ingestion completed with ID: {} (deduplicated={})",
                result.record().id(), result.deduplicated());
        return singleRecordResponse(result);
    }

    /**
     * Backwards-compatible no-header entry point for direct (non-MVC) callers.
     */
    public ResponseEntity<?> ingestJson(Map<String, Object> payload) {
        return ingestJson(payload, DEFAULT_SOURCE, null);
    }

    @PostMapping(value = "/csv", consumes = "text/csv")
    public ResponseEntity<?> ingestCsv(
            @RequestBody String csv,
            @RequestHeader(value = SOURCE_HEADER, required = false, defaultValue = DEFAULT_SOURCE)
            @Size(max = MAX_SOURCE_LENGTH) String source) {

        String effectiveSource = normalizeSource(source, DEFAULT_SOURCE);
        log.info("Received CSV ingestion request from source={}", effectiveSource);

        List<Map<String, Object>> payloads = parseCsvContentMultipleRows(csv);
        String batchId = UUID.randomUUID().toString();
        BatchIngestionResult result = ingestionService.ingestBatchDetailed(
                effectiveSource, "CSV", payloads, batchId);
        log.info("CSV batch batchId={} persisted={} quarantined={}",
                batchId, result.records().size(), result.quarantined().size());
        return batchResponse(result, payloads.size());
    }

    public ResponseEntity<?> ingestCsv(String csv) {
        return ingestCsv(csv, DEFAULT_SOURCE);
    }

    @PostMapping(value = "/xml", consumes = MediaType.APPLICATION_XML_VALUE)
    public ResponseEntity<?> ingestXml(
            @RequestBody String xml,
            @RequestHeader(value = SOURCE_HEADER, required = false, defaultValue = DEFAULT_SOURCE)
            @Size(max = MAX_SOURCE_LENGTH) String source,
            @RequestHeader(value = IDEMPOTENCY_HEADER, required = false)
            @Size(max = MAX_IDEMPOTENCY_KEY_LENGTH) String idempotencyKey) {

        String effectiveSource = normalizeSource(source, DEFAULT_SOURCE);
        log.info("Received XML ingestion request from source={} idempotent={}",
                effectiveSource, idempotencyKey != null && !idempotencyKey.isBlank());

        Map<String, Object> map = parseXmlContent(xml);
        IngestionResult result = ingestionService.ingest(effectiveSource, "XML", map,
                normalizeIdempotencyKey(idempotencyKey), null);
        log.info("XML ingestion completed with ID: {} (deduplicated={})",
                result.record().id(), result.deduplicated());
        return singleRecordResponse(result);
    }

    public ResponseEntity<?> ingestXml(String xml) {
        return ingestXml(xml, DEFAULT_SOURCE, null);
    }

    @PostMapping(value = "/file", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public ResponseEntity<?> ingestFile(
            @RequestParam("file") MultipartFile file,
            @RequestParam(value = "type", defaultValue = "JSON") String type,
            @RequestHeader(value = SOURCE_HEADER, required = false)
            @Size(max = MAX_SOURCE_LENGTH) String source,
            @RequestHeader(value = IDEMPOTENCY_HEADER, required = false)
            @Size(max = MAX_IDEMPOTENCY_KEY_LENGTH) String idempotencyKey) {

        // File uploads keep their historical default source ("file-upload") but
        // honour an explicit X-Source header.
        String effectiveSource = normalizeSource(source, "file-upload");
        String batchId = UUID.randomUUID().toString();
        String idempotency = normalizeIdempotencyKey(idempotencyKey);

        log.info("Received file upload request for type={} source={} batchId={}",
                type, effectiveSource, batchId);
        if (file.isEmpty()) {
            log.warn("Received empty file upload request");
            throw new IllegalArgumentException("File is empty");
        }

        String content;
        try {
            content = new String(file.getBytes(), StandardCharsets.UTF_8);
        } catch (java.io.IOException e) {
            throw new IllegalArgumentException("Failed to read uploaded file", e);
        }
        String normalizedType = type.toUpperCase();

        return switch (normalizedType) {
            case "JSON" -> {
                Map<String, Object> payload = parseJsonContent(content);
                IngestionResult result = ingestionService.ingest(effectiveSource, normalizedType,
                        payload, idempotency, batchId);
                log.info("Successfully saved JSON file upload with ID: {}", result.record().id());
                yield fileSingleResponse(result, "Ingested successfully. ID = " + result.record().id());
            }
            case "XML" -> {
                Map<String, Object> payload = parseXmlContent(content);
                IngestionResult result = ingestionService.ingest(effectiveSource, normalizedType,
                        payload, idempotency, batchId);
                log.info("Successfully saved XML file upload with ID: {}", result.record().id());
                yield fileSingleResponse(result, "Ingested successfully. ID = " + result.record().id());
            }
            case "CSV" -> {
                List<Map<String, Object>> payloads = parseCsvContentMultipleRows(content);
                BatchIngestionResult result = ingestionService.ingestBatchDetailed(effectiveSource,
                        normalizedType, payloads, batchId);
                log.info("CSV file upload batchId={} persisted={} quarantined={}",
                        batchId, result.records().size(), result.quarantined().size());
                if (result.hasQuarantine()) {
                    yield batchResponse(result, payloads.size());
                }
                yield ResponseEntity.ok("Ingested " + result.records().size() + " records successfully.");
            }
            default -> {
                log.warn("Unsupported file type: {}", type);
                throw new IllegalArgumentException("Unsupported type: " + type);
            }
        };
    }

    public ResponseEntity<?> ingestFile(MultipartFile file, String type) {
        return ingestFile(file, type, null, null);
    }

    private ResponseEntity<?> singleRecordResponse(IngestionResult result) {
        if (result.deduplicated()) {
            return ResponseEntity.ok()
                    .header(REPLAY_HEADER, "true")
                    .body(result.record());
        }
        return ResponseEntity.status(HttpStatus.CREATED).body(result.record());
    }

    /**
     * Batch response for CSV ingestion.
     *
     * <p>When every row passed the data quality gate the response is unchanged
     * from the pre-gate contract: {@code 201} with the list of persisted
     * records. When at least one row was rejected the response is {@code 422}
     * and carries both the persisted records and the quarantine details
     * (row number, quarantine id and schema validation issues) so the caller
     * can fix and replay the rejected rows.
     */
    private ResponseEntity<?> batchResponse(BatchIngestionResult result, int totalRows) {
        if (!result.hasQuarantine()) {
            return ResponseEntity.status(HttpStatus.CREATED).body(result.records());
        }

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("timestamp", Instant.now());
        body.put("status", HttpStatus.UNPROCESSABLE_ENTITY.value());
        body.put("error", "Unprocessable Entity");
        body.put("message", result.quarantined().size() + " of " + totalRows
                + " row(s) failed schema validation and were quarantined");
        body.put("records", result.records());
        body.put("quarantined", result.quarantined());
        return new ResponseEntity<>(body, HttpStatus.UNPROCESSABLE_ENTITY);
    }

    private ResponseEntity<?> fileSingleResponse(IngestionResult result, String message) {
        if (result.deduplicated()) {
            return ResponseEntity.ok().header(REPLAY_HEADER, "true").body(message);
        }
        return ResponseEntity.ok(message);
    }

    private static String normalizeSource(String source, String fallback) {
        if (source == null || source.isBlank()) {
            return fallback;
        }
        String trimmed = source.trim();
        if (trimmed.length() > MAX_SOURCE_LENGTH) {
            throw new IllegalArgumentException(
                    "X-Source must be at most " + MAX_SOURCE_LENGTH + " characters");
        }
        return trimmed;
    }

    private static String normalizeIdempotencyKey(String idempotencyKey) {
        if (idempotencyKey == null || idempotencyKey.isBlank()) {
            return null;
        }
        String trimmed = idempotencyKey.trim();
        if (trimmed.length() > MAX_IDEMPOTENCY_KEY_LENGTH) {
            throw new IllegalArgumentException(
                    "Idempotency-Key must be at most " + MAX_IDEMPOTENCY_KEY_LENGTH + " characters");
        }
        return trimmed;
    }

    private Map<String, Object> parseJsonContent(String json) {
        try {
            return objectMapper.readValue(json, new TypeReference<>() {});
        } catch (Exception e) {
            throw new IllegalArgumentException("Failed to parse JSON payload", e);
        }
    }

    /**
     * Removes a leading UTF-8 BOM ({@code U+FEFF}) if present. Otherwise returns
     * the input unchanged. Returns {@code null} if the input is {@code null}.
     */
    public static String stripUtf8Bom(String input) {
        if (input == null || input.isEmpty()) {
            return input;
        }
        if (input.charAt(0) == '\uFEFF') {
            return input.substring(1);
        }
        return input;
    }

    private Map<String, Object> parseXmlContent(String xml) {
        try {
            return xmlMapper.readValue(xml, new TypeReference<>() {});
        } catch (Exception e) {
            throw new IllegalArgumentException("Failed to parse XML payload", e);
        }
    }

    private List<Map<String, Object>> parseCsvContentMultipleRows(String csv) {
        String normalized = stripUtf8Bom(csv);
        List<ValidationIssue> issues = new ArrayList<>();
        List<Map<String, Object>> payloads = new ArrayList<>();

        try (CSVParser parser = CSVParser.parse(normalized,
                CSVFormat.DEFAULT.withFirstRecordAsHeader())) {

            // Duplicate header detection: parse the header line directly so we can
            // catch repeated names before the per-row loop runs.
            String[] headers = parser.getHeaderNames().toArray(new String[0]);
            java.util.Set<String> seen = new java.util.HashSet<>();
            for (String h : headers) {
                if (!seen.add(h)) {
                    issues.add(ValidationIssue.of("csv.header",
                            "duplicate CSV header: '" + h + "'"));
                }
            }
            if (!issues.isEmpty()) {
                throw new RecordValidationException(issues, 0);
            }

            List<org.apache.commons.csv.CSVRecord> records = parser.getRecords();
            if (records.isEmpty()) {
                throw new IllegalArgumentException("CSV has no data rows");
            }

            int expectedColumns = parser.getHeaderMap().size();
            int rowNumber = 1;
            int recordIdx = 0;
            for (var record : records) {
                rowNumber++;
                // Detect ragged rows BEFORE accessing cells — accessing a header
                // that doesn't exist in a short row throws IllegalArgumentException
                // inside Apache Commons CSV, which we don't want to mistake for a
                // parse failure.
                if (record.size() != expectedColumns) {
                    issues.add(ValidationIssue.of(rowNumber, "csv.row",
                            "expected " + expectedColumns + " columns, got " + record.size()));
                    recordIdx++;
                    continue;
                }
                Map<String, Object> map = new LinkedHashMap<>();
                for (String header : headers) {
                    String raw = record.isMapped(header) ? record.get(header) : null;
                    Object value;
                    // Empty field semantics: empty string -> null. Per the
                    // documented contract, the parser is responsible for this
                    // distinction; the normaliser never sees the empty string.
                    if (raw == null || raw.isEmpty()) {
                        value = null;
                    } else {
                        value = coerceScalar(raw);
                    }
                    map.put(header, value);
                }
                payloads.add(map);
                recordIdx++;
            }
        } catch (RecordValidationException e) {
            throw e;
        } catch (Exception e) {
            throw new IllegalArgumentException("Failed to parse CSV payload", e);
        }

        if (!issues.isEmpty()) {
            throw new RecordValidationException(issues, 0);
        }
        return payloads;
    }

    /**
     * Numeric coercion for CSV cell values. Strings that parse as integers
     * become {@link Long}; everything else stays a {@link String}. This is a
     * parsing concern (the consumer expects typed numbers, not stringified
     * ones) so it lives here rather than in the normalisation layer.
     */
    private static Object coerceScalar(String value) {
        try {
            return Long.parseLong(value);
        } catch (NumberFormatException ignored) {
            return value;
        }
    }
}

