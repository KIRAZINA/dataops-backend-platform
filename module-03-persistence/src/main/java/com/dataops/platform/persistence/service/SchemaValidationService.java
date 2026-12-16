package com.dataops.platform.persistence.service;

import com.dataops.platform.common.exception.ValidationIssue;
import com.dataops.platform.persistence.entity.DataSchemaEntity;
import com.dataops.platform.persistence.repository.jpa.JpaDataSchemaRepository;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.networknt.schema.JsonSchema;
import com.networknt.schema.JsonSchemaFactory;
import com.networknt.schema.SpecVersion;
import com.networknt.schema.ValidationMessage;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * The schema gate that every ingestion passes through.
 *
 * <p>The service is deliberately <b>pass-through when nothing is registered</b>:
 * a {@code (source, type)} pair without an active schema returns an empty issue
 * list, so existing pipelines keep working exactly as before this gate existed.
 * Only pairs with an active schema are validated.
 *
 * <p>Compiled {@link JsonSchema} instances are cached by
 * {@code (source, type, version)}. A registry update bumps the version, which
 * naturally produces a new cache key; {@link #invalidateAll()} is additionally
 * called on every registry write so deactivations take effect immediately.
 */
@Slf4j
@Service
public class SchemaValidationService {

    /** Bounded so a flood of one-off sources cannot grow the heap without limit. */
    private static final int MAX_CACHED_SCHEMAS = 500;

    private final JpaDataSchemaRepository schemaRepository;
    private final ObjectMapper objectMapper;
    private final JsonSchemaFactory jsonSchemaFactory;
    private final Cache<SchemaKey, JsonSchema> compiledSchemas;

    public SchemaValidationService(JpaDataSchemaRepository schemaRepository, ObjectMapper objectMapper) {
        this.schemaRepository = schemaRepository;
        this.objectMapper = objectMapper;
        // Draft 2020-12 is the default dialect; a schema that declares its own
        // "$schema" is still honoured by the factory.
        this.jsonSchemaFactory = JsonSchemaFactory.getInstance(SpecVersion.VersionFlag.V202012);
        this.compiledSchemas = Caffeine.newBuilder()
                .maximumSize(MAX_CACHED_SCHEMAS)
                .build();
    }

    /**
     * Validates {@code payload} against the active schema registered for
     * {@code (source, type)}.
     *
     * @return an empty list when no active schema exists (pass-through), when
     *         the payload is valid, or when a stored schema can no longer be
     *         compiled (logged at error level; the gate fails open so a bad
     *         registry row cannot halt ingestion for the whole platform).
     */
    @Transactional(readOnly = true)
    public List<ValidationIssue> validate(String source, String type, Map<String, Object> payload) {
        if (source == null || source.isBlank() || type == null || type.isBlank()) {
            return List.of();
        }

        Optional<DataSchemaEntity> registered = schemaRepository.findBySourceAndType(source, type);
        if (registered.isEmpty() || !registered.get().isActive()) {
            return List.of();
        }

        DataSchemaEntity schema = registered.get();
        JsonSchema compiled;
        try {
            compiled = compiledSchemas.get(
                    new SchemaKey(schema.getSource(), schema.getType(), schema.getVersion()),
                    key -> compile(schema.getSchemaDefinition()));
        } catch (RuntimeException e) {
            log.error("Active schema for source={} type={} version={} is not compilable; "
                            + "allowing record through without validation: {}",
                    schema.getSource(), schema.getType(), schema.getVersion(), e.getMessage(), e);
            return List.of();
        }

        JsonNode instance = objectMapper.valueToTree(payload == null ? Map.of() : payload);
        return compiled.validate(instance).stream()
                .sorted(Comparator.comparing(message -> message.getInstanceLocation().toString()))
                .map(message -> ValidationIssue.of(fieldOf(message), message.getMessage()))
                .toList();
    }

    /**
     * Rejects schema documents that cannot be compiled. Called by the registry
     * on every write so an invalid schema never becomes active.
     *
     * @throws IllegalArgumentException when the document is not a JSON object
     *                                  or cannot be compiled as a schema
     */
    public void assertValidSchema(JsonNode schemaNode) {
        if (schemaNode == null || !schemaNode.isObject()) {
            throw new IllegalArgumentException("Schema definition must be a JSON object");
        }
        try {
            jsonSchemaFactory.getSchema(schemaNode);
        } catch (RuntimeException e) {
            throw new IllegalArgumentException("Invalid JSON Schema: " + e.getMessage(), e);
        }
    }

    /**
     * Drops every compiled schema. Invoked after a registry create/update/
     * deactivate so the next validation observes the new revision.
     */
    public void invalidateAll() {
        compiledSchemas.invalidateAll();
    }

    /**
     * Compiles a stored schema document.
     *
     * @throws IllegalArgumentException when the document is not valid JSON
     */
    public JsonSchema compile(String schemaDefinition) {
        if (schemaDefinition == null || schemaDefinition.isBlank()) {
            throw new IllegalArgumentException("Schema definition must not be blank");
        }
        try {
            return jsonSchemaFactory.getSchema(objectMapper.readTree(schemaDefinition));
        } catch (JsonProcessingException e) {
            throw new IllegalArgumentException("Schema definition is not valid JSON", e);
        }
    }

    private static String fieldOf(ValidationMessage message) {
        String location = message.getInstanceLocation() == null
                ? null
                : message.getInstanceLocation().toString();
        if (location == null || location.isEmpty() || "$".equals(location) || "/".equals(location)) {
            return null;
        }
        return location;
    }

    private record SchemaKey(String source, String type, int version) {
    }
}
