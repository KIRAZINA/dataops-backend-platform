package com.dataops.platform.inmemory.api;

import com.dataops.platform.common.context.LineageContext;
import com.dataops.platform.common.dto.PagedResponse;
import com.dataops.platform.common.exception.ValidationIssue;
import com.dataops.platform.common.model.DataRecord;
import com.dataops.platform.inmemory.api.dto.QuarantinedRecordResponse;
import com.dataops.platform.inmemory.service.IngestionService;
import com.dataops.platform.persistence.entity.QuarantineStatus;
import com.dataops.platform.persistence.entity.QuarantinedRecordEntity;
import com.dataops.platform.persistence.service.QuarantineService;
import com.dataops.platform.persistence.service.SchemaValidationService;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.swagger.v3.oas.annotations.Operation;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.Size;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Quarantine operator API.
 *
 * <p>Payloads rejected by the data quality gate are listed here, can be
 * replayed against the current schema, or discarded. All routes are under
 * {@code /api/**} and therefore require {@code X-API-Key}.
 */
@Slf4j
@RestController
@RequestMapping("/api/v1/quarantine")
@Validated
@RequiredArgsConstructor
public class QuarantineController {

    private static final int MAX_SOURCE_LENGTH = 255;
    private static final int MAX_PAGE_SIZE = 500;

    private final QuarantineService quarantineService;
    private final SchemaValidationService schemaValidationService;
    private final IngestionService ingestionService;
    private final ObjectMapper objectMapper;

    /**
     * Paginated list of rows still in {@code QUARANTINED} status, newest first.
     */
    @GetMapping
    @Operation(summary = "List quarantined records")
    public PagedResponse<QuarantinedRecordResponse> list(
            @RequestParam(required = false) @Size(max = MAX_SOURCE_LENGTH) String source,
            @RequestParam(defaultValue = "0") @Min(0) int page,
            @RequestParam(defaultValue = "20") @Min(1) @Max(MAX_PAGE_SIZE) int pageSize) {

        Page<QuarantinedRecordEntity> result = quarantineService.findQuarantined(
                source, PageRequest.of(page, pageSize));

        List<QuarantinedRecordResponse> content = result.getContent().stream()
                .map(entity -> QuarantinedRecordResponse.from(entity, objectMapper))
                .toList();

        return PagedResponse.of(content, page, pageSize, result.getTotalElements());
    }

    /**
     * Counts per lifecycle state, always containing all three keys (zero when
     * the state is unused) so dashboards can plot fixed series.
     */
    @GetMapping("/stats")
    @Operation(summary = "Counts of quarantined records by status")
    public Map<String, Long> stats() {
        Map<String, Long> stats = new LinkedHashMap<>();
        stats.put(QuarantineStatus.QUARANTINED.name(),
                quarantineService.countByStatus(QuarantineStatus.QUARANTINED));
        stats.put(QuarantineStatus.REPLAYED.name(),
                quarantineService.countByStatus(QuarantineStatus.REPLAYED));
        stats.put(QuarantineStatus.DISCARDED.name(),
                quarantineService.countByStatus(QuarantineStatus.DISCARDED));
        return stats;
    }

    /**
     * Re-run ingestion for a quarantined row against the <em>current</em>
     * schema.
     *
     * <ul>
     *   <li>{@code 200} with the ingested {@link DataRecord} when the payload
     *       now passes; the row is marked {@code REPLAYED} and normal
     *       persistence/outbox/in-memory writes happen with the original
     *       lineage metadata.</li>
     *   <li>{@code 422} when it still fails; stored issues are refreshed.</li>
     *   <li>{@code 404} when the id does not exist.</li>
     *   <li>{@code 400} when the row is not {@code QUARANTINED}.</li>
     * </ul>
     */
    @PostMapping("/{id}/replay")
    @Operation(summary = "Replay a quarantined record against the current schema")
    public ResponseEntity<?> replay(@PathVariable Long id) {
        QuarantinedRecordEntity entity = quarantineService.findById(id).orElse(null);
        if (entity == null) {
            return ResponseEntity.notFound().build();
        }
        if (entity.getStatus() != QuarantineStatus.QUARANTINED) {
            throw new IllegalArgumentException("Quarantine record " + id
                    + " is not in QUARANTINED status (current: " + entity.getStatus() + ")");
        }

        Map<String, Object> payload = readPayload(entity);
        List<ValidationIssue> issues =
                schemaValidationService.validate(entity.getSource(), entity.getType(), payload);

        if (!issues.isEmpty()) {
            quarantineService.updateErrors(id, issues);
            log.info("Replay of quarantine id={} still fails source={} type={} issues={}",
                    id, entity.getSource(), entity.getType(), issues.size());
            return stillInvalid(entity, issues);
        }

        DataRecord record = ingestWithOriginalLineage(entity, payload);
        quarantineService.markReplayed(id);
        log.info("Replayed quarantine id={} into persisted record id={}", id, record.id());
        return ResponseEntity.ok(record);
    }

    /**
     * Mark a quarantined row as discarded. The payload is retained for audit
     * but excluded from replay/listings.
     */
    @DeleteMapping("/{id}")
    @Operation(summary = "Discard a quarantined record")
    public ResponseEntity<Void> discard(@PathVariable Long id) {
        return quarantineService.markDiscarded(id)
                ? ResponseEntity.noContent().build()
                : ResponseEntity.notFound().build();
    }

    private DataRecord ingestWithOriginalLineage(QuarantinedRecordEntity entity,
                                                 Map<String, Object> payload) {
        String previous = LineageContext.getCorrelationId();
        try {
            if (hasText(entity.getCorrelationId())) {
                LineageContext.setCorrelationId(entity.getCorrelationId());
            }
            return ingestionService.ingest(entity.getSource(), entity.getType(), payload,
                    entity.getIdempotencyKey(), entity.getBatchId()).record();
        } finally {
            if (hasText(previous)) {
                LineageContext.setCorrelationId(previous);
            } else {
                LineageContext.clear();
            }
        }
    }

    private Map<String, Object> readPayload(QuarantinedRecordEntity entity) {
        try {
            return objectMapper.readValue(entity.getPayload(),
                    new TypeReference<Map<String, Object>>() {
                    });
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(
                    "Quarantine record " + entity.getId() + " has an unreadable payload", e);
        }
    }

    private ResponseEntity<Object> stillInvalid(QuarantinedRecordEntity entity,
                                                List<ValidationIssue> issues) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("timestamp", Instant.now());
        body.put("status", HttpStatus.UNPROCESSABLE_ENTITY.value());
        body.put("error", "Unprocessable Entity");
        body.put("message", "Record " + entity.getId()
                + " still fails schema validation for source=" + entity.getSource()
                + " type=" + entity.getType() + " (" + issues.size() + " issue(s))");
        body.put("quarantineId", entity.getId());
        body.put("source", entity.getSource());
        body.put("type", entity.getType());
        body.put("errors", issues);
        return new ResponseEntity<>(body, HttpStatus.UNPROCESSABLE_ENTITY);
    }

    private static boolean hasText(String value) {
        return value != null && !value.isBlank();
    }
}
