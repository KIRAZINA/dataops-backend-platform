package com.dataops.platform.persistence.service;

import com.dataops.platform.persistence.entity.DataSchemaEntity;
import com.dataops.platform.persistence.repository.jpa.JpaDataSchemaRepository;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.Optional;

/**
 * CRUD surface for the JSON Schema registry.
 *
 * <p>Writes are validated (compiled) before they are stored, and every write
 * invalidates the compiled-schema cache in {@link SchemaValidationService} so
 * the gate immediately observes the new revision.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class SchemaRegistryService {

    private static final int MAX_SOURCE_LENGTH = 255;
    private static final int MAX_TYPE_LENGTH = 50;

    private final JpaDataSchemaRepository schemaRepository;
    private final SchemaValidationService schemaValidationService;
    private final ObjectMapper objectMapper;

    /**
     * Creates or updates the schema for {@code (source, type)}.
     *
     * <p>On update the revision is incremented and the row is re-activated.
     *
     * @throws IllegalArgumentException when the source/type is blank or too
     *                                  long, or when the document is not a
     *                                  compilable JSON Schema
     */
    @Transactional
    public DataSchemaEntity upsert(String source, String type, JsonNode schemaNode) {
        String normalizedSource = requireText(source, "source", MAX_SOURCE_LENGTH);
        String normalizedType = requireText(type, "type", MAX_TYPE_LENGTH);
        schemaValidationService.assertValidSchema(schemaNode);

        String definition;
        try {
            definition = objectMapper.writeValueAsString(schemaNode);
        } catch (JsonProcessingException e) {
            throw new IllegalArgumentException("Schema definition could not be serialized", e);
        }

        DataSchemaEntity entity = schemaRepository
                .findBySourceAndType(normalizedSource, normalizedType)
                .orElseGet(() -> DataSchemaEntity.builder()
                        .source(normalizedSource)
                        .type(normalizedType)
                        .version(0)
                        .active(true)
                        .build());

        entity.setVersion(entity.getVersion() + 1);
        entity.setSchemaDefinition(definition);
        entity.setActive(true);

        DataSchemaEntity saved = schemaRepository.save(entity);
        schemaValidationService.invalidateAll();
        log.info("Registered schema source={} type={} version={}",
                saved.getSource(), saved.getType(), saved.getVersion());
        return saved;
    }

    @Transactional(readOnly = true)
    public List<DataSchemaEntity> findAll() {
        return schemaRepository.findAllByOrderBySourceAscTypeAsc();
    }

    @Transactional(readOnly = true)
    public Optional<DataSchemaEntity> find(String source, String type) {
        if (source == null || source.isBlank() || type == null || type.isBlank()) {
            return Optional.empty();
        }
        return schemaRepository.findBySourceAndType(source, type);
    }

    /**
     * Soft-deletes the schema (marks it inactive).
     *
     * @return {@code true} when a schema existed and was deactivated,
     *         {@code false} when no schema is registered for the pair
     */
    @Transactional
    public boolean deactivate(String source, String type) {
        Optional<DataSchemaEntity> existing = find(source, type);
        if (existing.isEmpty()) {
            return false;
        }
        DataSchemaEntity entity = existing.get();
        entity.setActive(false);
        schemaRepository.save(entity);
        schemaValidationService.invalidateAll();
        log.info("Deactivated schema source={} type={}", source, type);
        return true;
    }

    private static String requireText(String value, String field, int maxLength) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(field + " must not be blank");
        }
        String trimmed = value.trim();
        if (trimmed.length() > maxLength) {
            throw new IllegalArgumentException(
                    field + " must be at most " + maxLength + " characters");
        }
        return trimmed;
    }
}
