package com.dataops.platform.inmemory.service;

import com.dataops.platform.common.context.LineageContext;
import com.dataops.platform.common.exception.RecordQuarantinedException;
import com.dataops.platform.common.exception.ValidationIssue;
import com.dataops.platform.common.model.DataRecord;
import com.dataops.platform.persistence.entity.PersistedRecord;
import com.dataops.platform.persistence.service.PersistenceService;
import com.dataops.platform.persistence.service.QuarantineService;
import com.dataops.platform.persistence.service.SchemaValidationService;
import com.dataops.platform.persistence.util.PayloadHasher;
import com.dataops.platform.streaming.outbox.OutboxEvent;
import com.dataops.platform.streaming.outbox.OutboxRepository;
import com.dataops.platform.streaming.outbox.OutboxStatus;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Supplier;

/**
 * Ingestion entry point: persists the record to JPA, appends a transactional
 * outbox row for the Kafka relay, then mirrors into the in-memory store.
 *
 * <p>The JPA insert and the outbox insert share one transaction (either both
 * rows commit or neither does), which is the core guarantee of the
 * transactional outbox pattern. The transaction is opened through a
 * {@link TransactionTemplate} rather than a method annotation so that the
 * idempotency pre-check and the post-commit in-memory mirror happen outside the
 * transaction boundary. That ordering matters for concurrent replays: the
 * authoritative row is visible before the request returns.
 *
 * <p>The outbox write is skipped entirely when Kafka is disabled
 * ({@code app.kafka.enabled=false}, the dev/test default) or when no
 * {@code OutboxRepository} bean is wired (standalone module-02 contexts without
 * JPA) — the NoOp bypass. The polling relay
 * ({@code OutboxRelayService}) is likewise conditional on the same property,
 * so disabled mode performs zero outbox I/O.
 *
 * <p><b>Idempotency.</b> When an {@code Idempotency-Key} is supplied, the
 * record previously stored for the same {@code (source, key)} pair is returned
 * with {@code deduplicated=true}, and nothing new is written. The composite
 * unique constraint in {@code V3} is the last line of defence for races
 * between application instances; a duplicate-key failure is converted into the
 * same replay result.
 *
 * <p><b>Data quality gate.</b> Before any write, the payload is validated
 * against the JSON Schema registered for {@code (source, type)}. Pairs without
 * an active schema are pass-through (zero behaviour change). A rejected
 * payload is stored in {@code quarantined_record} in its own transaction and
 * {@link RecordQuarantinedException} is thrown; nothing reaches
 * {@code persisted_record}, the outbox, or the in-memory mirror.
 *
 * <p><b>Observability.</b> When a Micrometer {@link MeterRegistry} is present,
 * the service records {@code dataops.records.ingested},
 * {@code dataops.records.deduplicated} and {@code dataops.records.quarantined}
 * counters. All metrics are optional and never affect ingestion.
 */
@Slf4j
@Service
public class IngestionService {

    private static final String OUTBOX_EVENT_TYPE = "DATA_RECORD_INGESTED";
    private static final String OUTBOX_DELETED_EVENT_TYPE = "RECORD_DELETED";

    private static final String METRIC_INGESTED = "dataops.records.ingested";
    private static final String METRIC_DEDUPLICATED = "dataops.records.deduplicated";
    private static final String METRIC_QUARANTINED = "dataops.records.quarantined";

    private final PersistenceService persistenceService;
    private final InMemoryStorageService storageService;

    @Autowired(required = false)
    private OutboxRepository outboxRepository;

    @Autowired(required = false)
    private ObjectMapper objectMapper;

    @Autowired(required = false)
    private SchemaValidationService schemaValidationService;

    @Autowired(required = false)
    private QuarantineService quarantineService;

    @Autowired(required = false)
    private MeterRegistry meterRegistry;

    /**
     * Optional so plain unit tests can instantiate this service without a
     * Spring context; production always has a single transaction manager.
     */
    @Autowired(required = false)
    private TransactionTemplate transactionTemplate;

    @Value("${app.kafka.enabled:false}")
    private boolean kafkaEnabled;

    public IngestionService(PersistenceService persistenceService, InMemoryStorageService storageService) {
        this.persistenceService = persistenceService;
        this.storageService = storageService;
    }

    /**
     * Backwards-compatible single-record ingestion without lineage headers.
     */
    public DataRecord ingest(String source, String type, Map<String, Object> payload) {
        return ingest(source, type, payload, null, null).record();
    }

    /**
     * Single-record ingestion with an optional idempotency key and batch id.
     * The correlation id is read from {@link LineageContext}, which is populated
     * by {@code CorrelationIdFilter} from the {@code X-Request-ID} header.
     */
    public IngestionResult ingest(String source, String type, Map<String, Object> payload,
                                  String idempotencyKey, String batchId) {
        String key = blankToNull(idempotencyKey);

        if (key != null) {
            Optional<PersistedRecord> existing =
                    persistenceService.findBySourceAndIdempotencyKey(source, key);
            if (existing.isPresent()) {
                log.info("Idempotent replay for source={} key={} -> record id={}",
                        source, key, existing.get().getId());
                incrementDeduplicated(source);
                return IngestionResult.replayed(toDataRecord(existing.get(), existing.get().getPayload()));
            }
        }

        String correlationId = LineageContext.getCorrelationId();
        rejectIfInvalid(source, type, payload, correlationId, batchId, key);
        String contentHash = PayloadHasher.hash(source, type, payload);

        DataRecord record;
        try {
            record = executeInTransaction(() ->
                    persistSingle(source, type, payload, correlationId, batchId, key, contentHash));
        } catch (DataIntegrityViolationException e) {
            // Concurrent duplicate with the same (source, idempotencyKey). The
            // insert transaction has rolled back, so the winner's row is now
            // readable and can be returned as the replay response.
            if (key != null) {
                Optional<PersistedRecord> existing =
                        persistenceService.findBySourceAndIdempotencyKey(source, key);
                if (existing.isPresent()) {
                    log.info("Concurrent idempotent replay for source={} key={} -> record id={}",
                            source, key, existing.get().getId());
                    incrementDeduplicated(source);
                    return IngestionResult.replayed(
                            toDataRecord(existing.get(), existing.get().getPayload()));
                }
            }
            throw new IllegalStateException("Failed to persist record to database", e);
        }

        saveToInMemoryStore(record);
        incrementIngested(source, type);
        return IngestionResult.created(record);
    }

    /**
     * Batch ingestion without an explicit batch id; a shared id is generated.
     */
    public List<DataRecord> ingestBatch(String source, String type,
                                        List<Map<String, Object>> payloads) {
        return ingestBatch(source, type, payloads, null);
    }

    /**
     * Batch ingestion. Every record in the batch shares {@code batchId} (a
     * generated id when none is supplied) and the current request's
     * correlation id. Each record gets its own deterministic content hash.
     *
     * <p>Rejected rows are quarantined and omitted from the returned list; use
     * {@link #ingestBatchDetailed} when the caller needs the quarantine
     * details (the CSV endpoint does).
     */
    public List<DataRecord> ingestBatch(String source, String type,
                                        List<Map<String, Object>> payloads,
                                        String batchId) {
        return ingestBatchDetailed(source, type, payloads, batchId).records();
    }

    /**
     * Batch ingestion with per-row data quality enforcement.
     *
     * <p>Each row is validated independently. Valid rows are persisted in one
     * transaction; invalid rows are quarantined individually (own transaction)
     * and reported back through {@link BatchIngestionResult#quarantined()}.
     * When no schema is registered for {@code (source, type)} every row passes,
     * so the pre-gate behaviour is preserved exactly.
     */
    public BatchIngestionResult ingestBatchDetailed(String source, String type,
                                                    List<Map<String, Object>> payloads,
                                                    String batchId) {
        String effectiveBatchId = blankToNull(batchId) != null
                ? batchId
                : UUID.randomUUID().toString();
        String correlationId = LineageContext.getCorrelationId();

        List<Map<String, Object>> validPayloads = new ArrayList<>(payloads.size());
        List<BatchIngestionResult.QuarantinedRow> quarantined = new ArrayList<>();

        for (int i = 0; i < payloads.size(); i++) {
            Map<String, Object> payload = payloads.get(i);
            int rowNumber = i + 1;
            List<ValidationIssue> issues = validate(source, type, payload);
            if (issues.isEmpty()) {
                validPayloads.add(payload);
                continue;
            }
            List<ValidationIssue> rowIssues = issues.stream()
                    .map(issue -> ValidationIssue.of(rowNumber, issue.field(), issue.message()))
                    .toList();
            Long quarantineId = quarantine(source, type, payload, rowIssues,
                    correlationId, effectiveBatchId, null);
            quarantined.add(new BatchIngestionResult.QuarantinedRow(rowNumber, quarantineId, rowIssues));
        }

        List<DataRecord> records = validPayloads.isEmpty()
                ? List.of()
                : executeInTransaction(() -> persistBatch(source, type, validPayloads,
                        correlationId, effectiveBatchId));

        records.forEach(this::saveToInMemoryStore);
        records.forEach(record -> incrementIngested(source, type));

        if (!quarantined.isEmpty()) {
            log.warn("Batch source={} type={} batchId={} quarantined {} of {} row(s)",
                    source, type, effectiveBatchId, quarantined.size(), payloads.size());
        }
        return new BatchIngestionResult(records, quarantined);
    }

    /**
     * Runs the schema gate, storing the payload in quarantine and throwing
     * {@link RecordQuarantinedException} when issues are found. No-op when no
     * schema is registered for the pair (or no validation service is wired in
     * plain unit tests).
     */
    private void rejectIfInvalid(String source, String type, Map<String, Object> payload,
                                 String correlationId, String batchId, String idempotencyKey) {
        List<ValidationIssue> issues = validate(source, type, payload);
        if (issues.isEmpty()) {
            return;
        }
        Long quarantineId = quarantine(source, type, payload, issues,
                correlationId, batchId, idempotencyKey);
        throw new RecordQuarantinedException(quarantineId, source, type, issues);
    }

    private List<ValidationIssue> validate(String source, String type, Map<String, Object> payload) {
        if (schemaValidationService == null) {
            return List.of();
        }
        return schemaValidationService.validate(source, type, payload);
    }

    private Long quarantine(String source, String type, Map<String, Object> payload,
                            List<ValidationIssue> issues, String correlationId,
                            String batchId, String idempotencyKey) {
        incrementQuarantined(source, type);
        if (quarantineService == null) {
            log.error("Schema validation rejected source={} type={} but no QuarantineService is wired",
                    source, type);
            return null;
        }
        return quarantineService.quarantine(source, type, payload, issues,
                correlationId, batchId, idempotencyKey).getId();
    }

    /**
     * Deletes a persisted record and keeps every derived store in sync.
     *
     * <p>The database delete and the {@code RECORD_DELETED} outbox event (only
     * when Kafka is enabled) share one transaction, so a consumer can never
     * observe a deletion event for a row that still exists. The in-memory
     * mirror is updated afterwards on a best-effort basis — it is a cache, not
     * the source of truth, so a failure there must not fail the delete.
     *
     * @return {@code true} when the record existed and was deleted,
     *         {@code false} when no record with that id exists
     */
    @Transactional
    public boolean deleteRecord(Long id) {
        if (id == null) {
            return false;
        }
        Optional<PersistedRecord> existing = persistenceService.findById(id);
        if (existing.isEmpty()) {
            return false;
        }

        PersistedRecord record = existing.get();
        persistenceService.deleteById(id);
        writeRecordDeletedOutbox(record);
        removeFromInMemoryStore(id);
        log.info("Deleted record id={} source={} type={}",
                id, record.getSource(), record.getType());
        return true;
    }

    private void writeRecordDeletedOutbox(PersistedRecord record) {
        if (!kafkaEnabled || outboxRepository == null) {
            return;
        }
        OutboxEvent outbox = OutboxEvent.builder()
                .aggregateId(String.valueOf(record.getId()))
                .eventType(OUTBOX_DELETED_EVENT_TYPE)
                .payload("{\"id\":\"" + record.getId()
                        + "\",\"source\":\"" + record.getSource() + "\"}")
                .status(OutboxStatus.PENDING)
                .retries(0)
                .correlationId(LineageContext.getCorrelationId())
                .build();
        outboxRepository.save(outbox);
    }

    private void removeFromInMemoryStore(Long id) {
        try {
            storageService.removeByKey(String.valueOf(id));
        } catch (Exception e) {
            log.warn("In-memory removal failed for deleted record id={} (DB delete already committed): {}",
                    id, e.getMessage());
        }
    }

    private void incrementIngested(String source, String type) {
        incrementCounter(METRIC_INGESTED, "source", source, "type", type);
    }

    private void incrementDeduplicated(String source) {
        incrementCounter(METRIC_DEDUPLICATED, "source", source);
    }

    private void incrementQuarantined(String source, String type) {
        incrementCounter(METRIC_QUARANTINED, "source", source, "type", type);
    }

    /**
     * Registers and increments a counter when a {@link MeterRegistry} is
     * available. Metrics are strictly best-effort: a registry failure must
     * never break ingestion.
     */
    private void incrementCounter(String name, String... tags) {
        if (meterRegistry == null) {
            return;
        }
        try {
            Counter.builder(name).tags(tags).register(meterRegistry).increment();
        } catch (Exception e) {
            log.debug("Failed to increment metric {}: {}", name, e.getMessage());
        }
    }

    private DataRecord persistSingle(String source, String type, Map<String, Object> payload,
                                     String correlationId, String batchId,
                                     String idempotencyKey, String contentHash) {
        PersistedRecord persisted;
        try {
            persisted = persistenceService.saveViaJpa(source, type, payload, correlationId,
                    batchId, idempotencyKey, contentHash);
        } catch (DataIntegrityViolationException e) {
            throw e;
        } catch (Exception e) {
            log.warn("Persistence failed for record", e);
            throw new IllegalStateException("Failed to persist record to database", e);
        }

        DataRecord record = toDataRecord(persisted, payload);
        writeOutboxEvent(persisted, record);
        return record;
    }

    private List<DataRecord> persistBatch(String source, String type,
                                          List<Map<String, Object>> payloads,
                                          String correlationId, String batchId) {
        List<PersistedRecord> persistedRecords;
        try {
            persistedRecords = persistenceService.saveBatchViaJpa(source, type, payloads,
                    batchId, correlationId);
        } catch (Exception e) {
            log.warn("Persistence failed for batch", e);
            throw new IllegalStateException("Failed to persist records to database", e);
        }

        List<DataRecord> records = new ArrayList<>(persistedRecords.size());
        for (int i = 0; i < persistedRecords.size(); i++) {
            DataRecord record = toDataRecord(persistedRecords.get(i), payloads.get(i));
            writeOutboxEvent(persistedRecords.get(i), record);
            records.add(record);
        }
        return records;
    }

    private void writeOutboxEvent(PersistedRecord persisted, DataRecord record) {
        if (!kafkaEnabled || outboxRepository == null) {
            return;
        }
        try {
            ObjectMapper mapper = objectMapper != null ? objectMapper : new ObjectMapper().findAndRegisterModules();
            OutboxEvent outbox = OutboxEvent.builder()
                    .aggregateId(String.valueOf(persisted.getId()))
                    .eventType(OUTBOX_EVENT_TYPE)
                    .payload(mapper.writeValueAsString(record))
                    .status(OutboxStatus.PENDING)
                    .retries(0)
                    .correlationId(persisted.getCorrelationId())
                    .build();
            outboxRepository.save(outbox);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Failed to serialize record for outbox", e);
        }
    }

    private void saveToInMemoryStore(DataRecord record) {
        try {
            storageService.saveRecord(record);
        } catch (Exception e) {
            log.warn("In-memory store save failed for record id={} (record already persisted to DB): {}",
                    record.id(), e.getMessage());
        }
    }

    private DataRecord toDataRecord(PersistedRecord persisted, Map<String, Object> payload) {
        LocalDateTime ingestedAt = persisted.getIngestedAt() != null
                ? persisted.getIngestedAt()
                : LocalDateTime.now();

        return DataRecord.builder()
                .key(String.valueOf(persisted.getId()))
                .source(persisted.getSource())
                .type(persisted.getType())
                .payload(Map.copyOf(payload))
                .timestamp(ingestedAt.atZone(ZoneId.systemDefault()).toInstant())
                .correlationId(persisted.getCorrelationId())
                .batchId(persisted.getBatchId())
                .contentHash(persisted.getContentHash() != null
                        ? persisted.getContentHash()
                        : PayloadHasher.hash(persisted.getSource(), persisted.getType(), payload))
                .idempotencyKey(persisted.getIdempotencyKey())
                .build();
    }

    private <T> T executeInTransaction(Supplier<T> work) {
        if (transactionTemplate == null) {
            // Plain unit-test path: no transaction manager available.
            return work.get();
        }
        return transactionTemplate.execute(status -> work.get());
    }

    private static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value;
    }
}
