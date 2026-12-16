package com.dataops.platform.inmemory.api;

import com.dataops.platform.inmemory.api.dto.SchemaResponse;
import com.dataops.platform.persistence.entity.DataSchemaEntity;
import com.dataops.platform.persistence.service.SchemaRegistryService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.swagger.v3.oas.annotations.Operation;
import jakarta.validation.constraints.Size;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/**
 * JSON Schema registry.
 *
 * <p>A registered schema activates the data quality gate for its
 * {@code (source, type)} pair. Requests to pairs without an active schema are
 * untouched. All routes are under {@code /api/**} and therefore require
 * {@code X-API-Key}.
 */
@Slf4j
@RestController
@RequestMapping("/api/v1/schemas")
@Validated
@RequiredArgsConstructor
public class SchemaRegistryController {

    private static final int MAX_SOURCE_LENGTH = 255;
    private static final int MAX_TYPE_LENGTH = 50;

    private final SchemaRegistryService schemaRegistryService;
    private final ObjectMapper objectMapper;

    /**
     * Create or update the schema for {@code (source, type)}.
     *
     * <p>The body is compiled as a JSON Schema before it is stored, so an
     * invalid schema is rejected with {@code 400} instead of silently
     * activating a gate that can never pass.
     */
    @PutMapping(value = "/{source}/{type}", consumes = MediaType.APPLICATION_JSON_VALUE)
    @Operation(summary = "Create or update a JSON Schema for a source/type pair")
    public ResponseEntity<SchemaResponse> upsert(
            @PathVariable @Size(max = MAX_SOURCE_LENGTH) String source,
            @PathVariable @Size(max = MAX_TYPE_LENGTH) String type,
            @RequestBody JsonNode schema) {

        DataSchemaEntity saved = schemaRegistryService.upsert(source, type, schema);
        log.info("Schema upserted source={} type={} version={}",
                saved.getSource(), saved.getType(), saved.getVersion());
        return ResponseEntity.ok(SchemaResponse.from(saved, objectMapper));
    }

    @GetMapping
    @Operation(summary = "List every registered JSON Schema")
    public List<SchemaResponse> list() {
        return schemaRegistryService.findAll().stream()
                .map(entity -> SchemaResponse.from(entity, objectMapper))
                .toList();
    }

    @GetMapping("/{source}/{type}")
    @Operation(summary = "Fetch the JSON Schema for a source/type pair")
    public ResponseEntity<SchemaResponse> get(
            @PathVariable @Size(max = MAX_SOURCE_LENGTH) String source,
            @PathVariable @Size(max = MAX_TYPE_LENGTH) String type) {

        return schemaRegistryService.find(source, type)
                .map(entity -> ResponseEntity.ok(SchemaResponse.from(entity, objectMapper)))
                .orElseGet(() -> ResponseEntity.notFound().build());
    }

    /**
     * Deactivate (soft-delete) the schema. Inactive schemas stop gating
     * ingestion immediately but are retained for audit and can be re-activated
     * by a later {@code PUT}.
     */
    @DeleteMapping("/{source}/{type}")
    @Operation(summary = "Deactivate the JSON Schema for a source/type pair")
    public ResponseEntity<Void> delete(
            @PathVariable @Size(max = MAX_SOURCE_LENGTH) String source,
            @PathVariable @Size(max = MAX_TYPE_LENGTH) String type) {

        return schemaRegistryService.deactivate(source, type)
                ? ResponseEntity.noContent().build()
                : ResponseEntity.notFound().build();
    }
}
