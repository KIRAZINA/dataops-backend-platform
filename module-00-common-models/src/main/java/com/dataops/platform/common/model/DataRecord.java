package com.dataops.platform.common.model;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.time.Instant;
import java.util.Map;

@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@JsonInclude(JsonInclude.Include.NON_NULL)
public class DataRecord {

    @NotBlank(message = "Key is required")
    private String key;

    @NotBlank(message = "Source is required")
    private String source;

    @NotBlank(message = "Type is required")
    private String type;

    @NotNull(message = "Payload cannot be null")
    private Map<String, Object> payload;

    @Builder.Default
    private Instant timestamp = Instant.now();

    /**
     * End-to-end correlation id propagated from the {@code X-Request-ID} HTTP
     * header through persistence and the Kafka record headers.
     */
    @JsonProperty("correlation_id")
    private String correlationId;

    /**
     * Identifier shared by every record produced by one batch upload
     * (CSV/file ingestion).
     */
    @JsonProperty("batch_id")
    private String batchId;

    /**
     * Deterministic SHA-256 hash of {@code source + type + canonical payload}.
     */
    @JsonProperty("content_hash")
    private String contentHash;

    /**
     * Client-supplied idempotency key scoped to {@code source}.
     */
    @JsonProperty("idempotency_key")
    private String idempotencyKey;

    /**
     * Convenience alias for {@link #getKey()} kept for Java API compatibility.
     * It is not a Jackson property; {@link #getKey()} is the single source of
     * the JSON {@code id} field, which avoids a duplicate-getter conflict.
     */
    @JsonIgnore
    public String id() { return key; }

    @JsonProperty("ingested_at")
    public Instant getTimestamp() { return timestamp; }

    @JsonProperty("data")
    public Map<String, Object> getPayload() { return payload; }

    @JsonProperty("id")
    public String getKey() {
        return key;
    }
}