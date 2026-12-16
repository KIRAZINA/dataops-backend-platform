package com.dataops.platform.persistence.entity;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import jakarta.persistence.UniqueConstraint;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;
import org.hibernate.annotations.CreationTimestamp;
import org.hibernate.annotations.UpdateTimestamp;

import java.time.LocalDateTime;

/**
 * Registered JSON Schema for one {@code (source, type)} pair.
 *
 * <p>At most one row exists per pair ({@code uq_schema_source_type}); an update
 * through the registry bumps {@link #version} and re-activates the row instead
 * of creating a second one. {@code schemaDefinition} is stored as SQL
 * {@code TEXT} and mapped as a plain {@code String} (never {@code @Lob}) so
 * Hibernate {@code validate} accepts the column on both H2 and PostgreSQL.
 */
@Entity
@Table(name = "data_schema",
        uniqueConstraints = {
                @UniqueConstraint(name = "uq_schema_source_type",
                        columnNames = {"source", "type"})
        })
@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class DataSchemaEntity {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(nullable = false, length = 255)
    private String source;

    @Column(nullable = false, length = 50)
    private String type;

    /**
     * Monotonically increasing schema revision. Purely informational for
     * clients and used as part of the compiled-schema cache key.
     */
    @Column(nullable = false)
    private int version;

    @Column(name = "schema_definition", nullable = false, columnDefinition = "TEXT")
    private String schemaDefinition;

    /**
     * Soft-delete flag. Inactive schemas are kept for audit and can be
     * re-activated by a subsequent registry update.
     */
    @Column(nullable = false)
    private boolean active;

    @Column(name = "created_at", nullable = false, updatable = false)
    @CreationTimestamp
    private LocalDateTime createdAt;

    @Column(name = "updated_at", nullable = false)
    @UpdateTimestamp
    private LocalDateTime updatedAt;
}
