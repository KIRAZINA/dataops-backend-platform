package com.dataops.platform.inmemory.api;

import com.dataops.platform.common.dto.PagedResponse;
import com.dataops.platform.common.model.DataRecord;
import com.dataops.platform.inmemory.service.IngestionService;
import com.dataops.platform.persistence.entity.PersistedRecord;
import com.dataops.platform.persistence.repository.jpa.RecordSpecifications;
import com.dataops.platform.persistence.service.PersistenceService;
import io.swagger.v3.oas.annotations.Parameter;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;
import org.springframework.data.jpa.domain.Specification;
import org.springframework.http.ResponseEntity;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.*;

import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * REST Controller for retrieving stored data records with pagination support.
 * Provides endpoints for browsing persisted records.
 *
 * <p>Query contract for {@code GET /api/v1/records}:
 * <ul>
 *   <li>{@code source} optional, exact match, max 255 chars</li>
 *   <li>{@code type}   optional, exact match, max 50 chars</li>
 *   <li>{@code from}   optional, ISO-8601 instant (e.g. {@code 2026-09-06T21:08:40Z}
 *       or {@code 2026-09-06T21:08:40+02:00}); inclusive lower bound, normalised to UTC</li>
 *   <li>{@code to}     optional, ISO-8601 instant; inclusive upper bound, normalised to UTC</li>
 *   <li>{@code payloadKey} optional, top-level payload field name, must be paired
 *       with {@code payloadValue}, pattern {@code ^[a-zA-Z0-9_.-]{1,128}$}</li>
 *   <li>{@code payloadValue} optional, exact string value for {@code payloadKey}
 *       (top-level only, max 255 chars), must be paired with {@code payloadKey}</li>
 *   <li>{@code sortBy} {@code ingestedAt} (default) or {@code id}; anything else -> 400</li>
 *   <li>{@code sortDir} {@code asc} or {@code desc}; anything else -> 400</li>
 *   <li>{@code page} 0-indexed page number (default 0)</li>
 *   <li>{@code pageSize} page size 1..500 (default 20)</li>
 * </ul>
 *
 * <p>Deterministic paging: {@code id} is always appended as a secondary sort in
 * the same direction as the primary. Without this, two records sharing an
 * {@code ingestedAt} timestamp would shuffle between pages.
 */
@Slf4j
@RestController
@RequestMapping("/api/v1/records")
@Validated
@RequiredArgsConstructor
public class RecordsController {

    private static final Set<String> ALLOWED_SORT_BY = Set.of("ingestedAt", "id");
    private static final Set<String> ALLOWED_SORT_DIR = Set.of("asc", "desc");
    private static final int MAX_SOURCE_LENGTH = 255;
    private static final int MAX_TYPE_LENGTH = 50;
    private static final int MAX_PAYLOAD_KEY_LENGTH = 128;
    private static final int MAX_PAYLOAD_VALUE_LENGTH = 255;
    private static final java.util.regex.Pattern PAYLOAD_KEY_PATTERN =
            java.util.regex.Pattern.compile("^[a-zA-Z0-9_.-]{1,128}$");

    private final PersistenceService persistenceService;
    private final IngestionService ingestionService;

    /**
     * Retrieve records with optional filters, sort, and pagination.
     *
     * <p>All filters are optional. When every filter is omitted, the predicate
     * is empty ({@code WHERE 1=1}) and the query degrades to a plain paged
     * {@code findAll}. When the result set is empty, the response is still
     * {@code 200} with {@code content: []} and {@code total_elements: 0} —
     * never 404.
     *
     * <p>{@code payloadKey} and {@code payloadValue} must be provided together;
     * supplying only one returns {@code 400}. When both are present the query
     * filters on an exact top-level JSON string field. PostgreSQL uses
     * {@code payload @> jsonb_build_object(key, value)} (GIN-indexable via
     * {@code idx_record_payload_gin}); H2 falls back to a deterministic
     * in-memory match. When both are omitted the existing Specification path
     * is used unchanged.
     */
    @GetMapping
    public ResponseEntity<PagedResponse<DataRecord>> getAllRecords(
            @Parameter(description = "Exact-match source filter. Max 255 chars.")
            @RequestParam(required = false) @Size(max = MAX_SOURCE_LENGTH) String source,

            @Parameter(description = "Exact-match type filter. Max 50 chars.")
            @RequestParam(required = false) @Size(max = MAX_TYPE_LENGTH) String type,

            @Parameter(description = "Inclusive lower bound on ingestedAt, ISO-8601 instant. "
                    + "Accepts any offset; normalised to UTC at the persistence boundary.")
            @RequestParam(required = false) Instant from,

            @Parameter(description = "Inclusive upper bound on ingestedAt, ISO-8601 instant.")
            @RequestParam(required = false) Instant to,

            @Parameter(description = "Top-level payload key to match. Must be paired with payloadValue; "
                    + "allowed characters: letters, digits, underscore, dot, hyphen (1..128 chars).")
            @RequestParam(required = false)
            @Size(max = MAX_PAYLOAD_KEY_LENGTH)
            @Pattern(regexp = "^[a-zA-Z0-9_.-]{1,128}$") String payloadKey,

            @Parameter(description = "Exact top-level payload string value to match. "
                    + "Must be paired with payloadKey; max 255 chars.")
            @RequestParam(required = false) @Size(max = MAX_PAYLOAD_VALUE_LENGTH) String payloadValue,

            @Parameter(description = "Sort field. One of: ingestedAt (default), id.")
            @RequestParam(defaultValue = "ingestedAt") String sortBy,

            @Parameter(description = "Sort direction. One of: asc, desc (default).")
            @RequestParam(defaultValue = "desc") String sortDir,

            @Parameter(description = "Zero-indexed page number.")
            @RequestParam(defaultValue = "0") @Min(0) int page,

            @Parameter(description = "Page size, 1..500.")
            @RequestParam(defaultValue = "20") @Min(1) @Max(500) int pageSize) {

        if (!ALLOWED_SORT_BY.contains(sortBy)) {
            throw new IllegalArgumentException(
                    "Invalid sortBy '" + sortBy + "'. Allowed values: " + ALLOWED_SORT_BY);
        }
        if (!ALLOWED_SORT_DIR.contains(sortDir)) {
            throw new IllegalArgumentException(
                    "Invalid sortDir '" + sortDir + "'. Allowed values: " + ALLOWED_SORT_DIR);
        }
        if (from != null && to != null && from.isAfter(to)) {
            throw new IllegalArgumentException(
                    "Invalid range: from (" + from + ") is after to (" + to + ")");
        }

        boolean hasPayloadKey = payloadKey != null;
        boolean hasPayloadValue = payloadValue != null;
        if (hasPayloadKey != hasPayloadValue) {
            throw new IllegalArgumentException(
                    "payloadKey and payloadValue must be provided together");
        }
        if (hasPayloadKey) {
            if (payloadKey.isBlank() || !PAYLOAD_KEY_PATTERN.matcher(payloadKey).matches()) {
                throw new IllegalArgumentException(
                        "Invalid payloadKey '" + payloadKey
                                + "'. Allowed pattern: ^[a-zA-Z0-9_.-]{1,128}$");
            }
            if (payloadValue.length() > MAX_PAYLOAD_VALUE_LENGTH) {
                throw new IllegalArgumentException(
                        "Invalid payloadValue: length must be <= " + MAX_PAYLOAD_VALUE_LENGTH);
            }
        }

        Sort.Direction direction = Sort.Direction.fromString(sortDir);
        Sort primary = Sort.by(direction, sortBy);
        Sort withTiebreaker = primary.and(Sort.by(direction, "id"));
        Pageable pageable = PageRequest.of(page, pageSize, withTiebreaker);

        Page<PersistedRecord> result;
        if (payloadKey == null) {
            Specification<PersistedRecord> spec =
                    RecordSpecifications.withFilters(source, type, from, to);
            result = persistenceService.findRecords(spec, pageable);
        } else {
            result = persistenceService.findRecords(
                    source, type, from, to, payloadKey, payloadValue, pageable);
        }

        List<DataRecord> records = result.getContent().stream()
                .map(this::toDataRecord)
                .collect(Collectors.toList());

        log.info("records.query source={} type={} from={} to={} payloadKey={} payloadValue={} "
                        + "sortBy={} sortDir={} page={} pageSize={} hits={} total={}",
                source, type, from, to, payloadKey, payloadValue, sortBy, sortDir,
                page, pageSize, records.size(), result.getTotalElements());

        return ResponseEntity.ok(PagedResponse.of(records, page, pageSize, result.getTotalElements()));
    }

    /**
     * Retrieve records filtered by source with pagination.
     *
     * <p>Kept for backwards compatibility — equivalent to
     * {@code GET /api/v1/records?source=<source>} but documented as a
     * dedicated route for callers that want to make the source filter
     * structurally mandatory. Uses the cached repository path internally.
     */
    @GetMapping("/by-source")
    public ResponseEntity<PagedResponse<DataRecord>> getRecordsBySource(
            @RequestParam @NotBlank @Size(max = MAX_SOURCE_LENGTH) String source,
            @RequestParam(defaultValue = "0") @Min(0) int page,
            @RequestParam(defaultValue = "20") @Min(1) @Max(500) int pageSize) {
        log.info("Retrieving records by source: {}, page={}, pageSize={}", source, page, pageSize);

        Pageable pageable = PageRequest.of(page, pageSize);
        Page<PersistedRecord> result = persistenceService.findBySourcePaged(source, pageable);

        List<DataRecord> records = result.getContent().stream()
                .map(this::toDataRecord)
                .collect(Collectors.toList());

        log.debug("Successfully retrieved {} records for page {} by source: {}", records.size(), page, source);

        return ResponseEntity.ok(PagedResponse.of(records, page, pageSize, result.getTotalElements()));
    }

    /**
     * Retrieve a single record by ID.
     *
     * <p>Uses an indexed JPA {@code findById} lookup rather than scanning the entire
     * record set, so this endpoint is O(1) in the database rather than O(n).
     *
     * @param id the record ID
     * @return the record if found, or 404 if not found
     */
    @GetMapping("/{id}")
    public ResponseEntity<DataRecord> getRecordById(@PathVariable @NotBlank String id) {
        log.info("Retrieving record by ID: {}", id);

        Long parsedId;
        try {
            parsedId = Long.parseLong(id);
        } catch (NumberFormatException e) {
            log.warn("Invalid record id format: {}", id);
            return ResponseEntity.notFound().build();
        }

        return persistenceService.findById(parsedId)
                .map(p -> {
                    log.debug("Successfully retrieved record with ID: {}", id);
                    return ResponseEntity.ok(toDataRecord(p));
                })
                .orElseGet(() -> {
                    log.warn("Record not found with ID: {}", id);
                    return ResponseEntity.notFound().build();
                });
    }

    /**
     * Delete a single record by ID.
     *
     * <p>Deletion is managed, not a raw repository call: the record row and a
     * {@code RECORD_DELETED} outbox event (when Kafka is enabled) are written in
     * one transaction, and the in-memory mirror plus analytics caches are
     * updated so the record disappears from every read path immediately.
     *
     * @param id the record ID
     * @return {@code 204 No Content} when deleted, {@code 404 Not Found} when
     *         the id is non-numeric or no such record exists
     */
    @DeleteMapping("/{id}")
    public ResponseEntity<Void> deleteRecord(@PathVariable @NotBlank String id) {
        log.info("Deleting record by ID: {}", id);

        Long parsedId;
        try {
            parsedId = Long.parseLong(id);
        } catch (NumberFormatException e) {
            log.warn("Invalid record id format for delete: {}", id);
            return ResponseEntity.notFound().build();
        }

        return ingestionService.deleteRecord(parsedId)
                ? ResponseEntity.noContent().build()
                : ResponseEntity.notFound().build();
    }

    private DataRecord toDataRecord(PersistedRecord persisted) {
        return DataRecord.builder()
                .key(String.valueOf(persisted.getId()))
                .source(persisted.getSource())
                .type(persisted.getType())
                .payload(persisted.getPayload())
                .timestamp(persisted.getIngestedAt().atZone(java.time.ZoneId.systemDefault()).toInstant())
                .correlationId(persisted.getCorrelationId())
                .batchId(persisted.getBatchId())
                .contentHash(persisted.getContentHash())
                .idempotencyKey(persisted.getIdempotencyKey())
                .build();
    }
}
