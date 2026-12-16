package com.dataops.platform.persistence.entity;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Index;
import jakarta.persistence.Table;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;
import org.hibernate.annotations.CreationTimestamp;

import java.time.LocalDateTime;

/**
 * A payload rejected by the data quality gate.
 *
 * <p>The original payload and the validation issues are stored as JSON text in
 * {@code TEXT} columns (never {@code @Lob}) so the row can be replayed verbatim
 * after the schema is fixed. Lineage metadata is copied from the rejected
 * request so quarantined data stays traceable end to end.
 */
@Entity
@Table(name = "quarantined_record",
        indexes = {
                @Index(name = "idx_quarantine_status_created",
                        columnList = "status, created_at"),
                @Index(name = "idx_quarantine_source", columnList = "source")
        })
@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class QuarantinedRecordEntity {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(nullable = false, length = 255)
    private String source;

    @Column(nullable = false, length = 50)
    private String type;

    /** Original payload, serialized as JSON. */
    @Column(nullable = false, columnDefinition = "TEXT")
    private String payload;

    /** JSON array of {@code ValidationIssue} objects. */
    @Column(name = "validation_errors", nullable = false, columnDefinition = "TEXT")
    private String validationErrors;

    @Column(name = "correlation_id", length = 64)
    private String correlationId;

    @Column(name = "batch_id", length = 64)
    private String batchId;

    @Column(name = "idempotency_key", length = 128)
    private String idempotencyKey;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 20)
    private QuarantineStatus status;

    @Column(name = "created_at", nullable = false, updatable = false)
    @CreationTimestamp
    private LocalDateTime createdAt;
}
