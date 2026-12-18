package com.dataops.platform.persistence.entity;

import com.dataops.platform.persistence.converter.MapToJsonConverter;
import jakarta.persistence.Column;
import jakarta.persistence.Convert;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Index;
import jakarta.persistence.SequenceGenerator;
import jakarta.persistence.Table;
import jakarta.persistence.UniqueConstraint;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;
import org.hibernate.annotations.CreationTimestamp;
import org.hibernate.annotations.JdbcTypeCode;

import java.time.LocalDateTime;
import java.util.Map;

@Entity
@Table(name = "persisted_record",
        indexes = {
                @Index(name = "idx_source", columnList = "source"),
                @Index(name = "idx_type", columnList = "type"),
                @Index(name = "idx_ingested_at", columnList = "ingested_at"),
                @Index(name = "idx_record_correlation_id", columnList = "correlation_id"),
                @Index(name = "idx_record_batch_id", columnList = "batch_id"),
                @Index(name = "idx_record_content_hash", columnList = "content_hash")
        },
        uniqueConstraints = {
                @UniqueConstraint(name = "uq_record_source_idempotency",
                        columnNames = {"source", "idempotency_key"})
        })
@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class PersistedRecord {

    @Id
    @GeneratedValue(strategy = GenerationType.SEQUENCE, generator = "persisted_record_seq_gen")
    @SequenceGenerator(name = "persisted_record_seq_gen",
            sequenceName = "persisted_record_seq",
            allocationSize = 50)
    private Long id;

    @Column(nullable = false, length = 255)
    private String source;

    @Column(nullable = false, length = 50)
    private String type;

    @Column(name = "ingested_at", nullable = false)
    private LocalDateTime ingestedAt;

    /**
     * JSON payload object; serialized through {@link MapToJsonConverter}.
     *
     * <p>Flyway V6 converts this column to {@code JSONB} on PostgreSQL and adds
     * the {@code idx_record_payload_gin} GIN index, while H2 keeps it as
     * {@code TEXT}. A custom dialect-aware Hibernate {@code JdbcType}
     * ({@code JsonPayloadJdbcType}) validates the mapping under
     * {@code ddl-auto=validate} on both databases and binds/reads the JSON
     * string appropriately ({@code Types.OTHER} to PostgreSQL {@code jsonb},
     * plain VARCHAR on H2).
     *
     * <p>Deliberately not {@code @Lob}: Hibernate maps a {@code @Lob} String to
     * JDBC {@code CLOB}, while both H2 ({@code CHARACTER LARGE OBJECT}) and
     * PostgreSQL ({@code text} exposed as {@code VARCHAR}) report different
     * type codes. Under {@code ddl-auto=validate} the CLOB expectation fails on
     * H2, so the payload is mapped as a plain (long) VARCHAR whose JDBC type
     * matches the migrated {@code TEXT} column on both databases.
     */
    @Convert(converter = MapToJsonConverter.class)
    @JdbcTypeCode(com.dataops.platform.persistence.hibernate.JsonPayloadJdbcType.JSON_PAYLOAD_SQL_TYPE)
    @Column(nullable = false, columnDefinition = "TEXT")
    private Map<String, Object> payload;

    @Column(name = "created_at", updatable = false)
    @CreationTimestamp
    private LocalDateTime createdAt;

    /**
     * Correlation id propagated from the {@code X-Request-ID} header.
     */
    @Column(name = "correlation_id", length = 64)
    private String correlationId;

    /**
     * Shared identifier for every record produced by one batch upload.
     */
    @Column(name = "batch_id", length = 64)
    private String batchId;

    /**
     * Client-supplied idempotency key, unique per {@code source}.
     */
    @Column(name = "idempotency_key", length = 128)
    private String idempotencyKey;

    /**
     * Deterministic SHA-256 payload hash (64 hex chars).
     */
    @Column(name = "content_hash", length = 64)
    private String contentHash;
}
