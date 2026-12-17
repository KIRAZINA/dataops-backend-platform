package com.dataops.platform.streaming.outbox;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Index;
import jakarta.persistence.SequenceGenerator;
import jakarta.persistence.Table;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;
import org.hibernate.annotations.CreationTimestamp;

import java.time.LocalDateTime;

/**
 * Persistent outbox row representing a single event waiting to be published to
 * Kafka (or any other downstream extension).
 *
 * <p>Written in the same {@code @Transactional} boundary as the originating
 * {@code PersistedRecord} insert. Read by {@code OutboxRelayService}'s
 * {@code @Scheduled} poll; updated to {@code PUBLISHED} or {@code FAILED} by
 * the same service after the publish attempt.
 *
 * <p>The composite index on {@code (status, created_at)} supports the relay's
 * "oldest PENDING events first" query without a full table scan.
 */
@Entity
@Table(name = "outbox_event",
        indexes = {
                @Index(name = "idx_outbox_status_created", columnList = "status, created_at")
        })
@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class OutboxEvent {

    @Id
    @GeneratedValue(strategy = GenerationType.SEQUENCE, generator = "outbox_event_seq_gen")
    @SequenceGenerator(name = "outbox_event_seq_gen",
            sequenceName = "outbox_event_seq",
            allocationSize = 50)
    private Long id;

    @Column(name = "aggregate_id", nullable = false, length = 255)
    private String aggregateId;

    @Column(name = "event_type", nullable = false, length = 100)
    private String eventType;

    /**
     * Stored as SQL {@code TEXT} (see {@code V2__create_outbox_table.sql}).
     * Deliberately not {@code @Lob}: Hibernate maps a {@code @Lob} String to
     * JDBC {@code CLOB}, whose type code does not validate against the
     * migrated {@code TEXT} column on H2 under {@code ddl-auto=validate}.
     */
    @Column(nullable = false, columnDefinition = "TEXT")
    private String payload;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 20)
    private OutboxStatus status;

    @Column(nullable = false)
    private int retries;

    @Column(name = "created_at", nullable = false, updatable = false)
    @CreationTimestamp
    private LocalDateTime createdAt;

    /**
     * Correlation id of the originating HTTP request. Propagated to the Kafka
     * record header {@code X-Request-ID} by the relay.
     */
    @Column(name = "correlation_id", length = 64)
    private String correlationId;
}
