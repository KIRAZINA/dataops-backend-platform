package com.dataops.platform.inmemory.api.dto;

import com.dataops.platform.common.exception.ValidationIssue;
import com.dataops.platform.persistence.entity.QuarantineStatus;
import com.dataops.platform.persistence.entity.QuarantinedRecordEntity;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.NullNode;

import java.time.LocalDateTime;
import java.util.List;

/**
 * API view of a quarantined payload.
 *
 * <p>{@code payload} and {@code validation_errors} are deserialized from the
 * stored JSON text so callers get structured values instead of escaped
 * strings. If the stored text cannot be parsed (out-of-band edit), the payload
 * degrades to a JSON null / a single synthetic issue rather than failing the
 * listing endpoint.
 */
public record QuarantinedRecordResponse(
        Long id,
        String source,
        String type,
        JsonNode payload,
        @JsonProperty("validation_errors") List<ValidationIssue> validationErrors,
        @JsonProperty("correlation_id") String correlationId,
        @JsonProperty("batch_id") String batchId,
        @JsonProperty("idempotency_key") String idempotencyKey,
        QuarantineStatus status,
        @JsonProperty("created_at") LocalDateTime createdAt) {

    public static QuarantinedRecordResponse from(QuarantinedRecordEntity entity,
                                                 ObjectMapper objectMapper) {
        JsonNode payloadNode;
        try {
            payloadNode = objectMapper.readTree(entity.getPayload());
        } catch (JsonProcessingException e) {
            payloadNode = NullNode.getInstance();
        }

        List<ValidationIssue> issues;
        try {
            issues = objectMapper.readValue(entity.getValidationErrors(),
                    new TypeReference<List<ValidationIssue>>() {
                    });
        } catch (JsonProcessingException e) {
            issues = List.of(new ValidationIssue(ValidationIssue.SINGLE_RECORD_ROW, null,
                    entity.getValidationErrors()));
        }

        return new QuarantinedRecordResponse(
                entity.getId(),
                entity.getSource(),
                entity.getType(),
                payloadNode,
                issues,
                entity.getCorrelationId(),
                entity.getBatchId(),
                entity.getIdempotencyKey(),
                entity.getStatus(),
                entity.getCreatedAt());
    }
}
