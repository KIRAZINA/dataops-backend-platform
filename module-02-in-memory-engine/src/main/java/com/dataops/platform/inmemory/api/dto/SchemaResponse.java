package com.dataops.platform.inmemory.api.dto;

import com.dataops.platform.persistence.entity.DataSchemaEntity;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.TextNode;

import java.time.LocalDateTime;

/**
 * API view of a registered JSON Schema.
 *
 * <p>{@code schema} is returned as parsed JSON (not an escaped string) so
 * clients can diff revisions without a second parse.
 */
public record SchemaResponse(
        Long id,
        String source,
        String type,
        int version,
        boolean active,
        JsonNode schema,
        @JsonProperty("created_at") LocalDateTime createdAt,
        @JsonProperty("updated_at") LocalDateTime updatedAt) {

    public static SchemaResponse from(DataSchemaEntity entity, ObjectMapper objectMapper) {
        JsonNode schemaNode;
        try {
            schemaNode = objectMapper.readTree(entity.getSchemaDefinition());
        } catch (JsonProcessingException e) {
            // A stored definition is always validated on write; fall back to the
            // raw text rather than failing the read path if a row was edited
            // out-of-band.
            schemaNode = TextNode.valueOf(entity.getSchemaDefinition());
        }
        return new SchemaResponse(
                entity.getId(),
                entity.getSource(),
                entity.getType(),
                entity.getVersion(),
                entity.isActive(),
                schemaNode,
                entity.getCreatedAt(),
                entity.getUpdatedAt());
    }
}
