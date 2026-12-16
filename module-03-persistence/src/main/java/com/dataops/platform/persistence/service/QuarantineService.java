package com.dataops.platform.persistence.service;

import com.dataops.platform.common.exception.ValidationIssue;
import com.dataops.platform.persistence.entity.QuarantineStatus;
import com.dataops.platform.persistence.entity.QuarantinedRecordEntity;
import com.dataops.platform.persistence.repository.jpa.JpaQuarantinedRecordRepository;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Durable storage for payloads rejected by the data quality gate.
 *
 * <p>{@link #quarantine} runs in its own {@code REQUIRES_NEW} transaction: the
 * caller throws {@code RecordQuarantinedException} after this method returns,
 * and the rejection must survive even if an enclosing ingestion transaction
 * rolls back. The quarantine row is the only durable artifact of a rejected
 * payload — no {@code persisted_record} or {@code outbox_event} row is written.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class QuarantineService {

    private final JpaQuarantinedRecordRepository quarantineRepository;
    private final ObjectMapper objectMapper;

    /**
     * Persists a rejected payload and its validation issues.
     *
     * @return the stored quarantine row (its id is surfaced to the caller)
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public QuarantinedRecordEntity quarantine(String source, String type,
                                              Map<String, Object> payload,
                                              List<ValidationIssue> issues,
                                              String correlationId,
                                              String batchId,
                                              String idempotencyKey) {
        QuarantinedRecordEntity entity = QuarantinedRecordEntity.builder()
                .source(source)
                .type(type)
                .payload(writeJson(payload == null ? Map.of() : payload, "payload"))
                .validationErrors(writeJson(issues == null ? List.of() : issues, "validation errors"))
                .correlationId(correlationId)
                .batchId(batchId)
                .idempotencyKey(idempotencyKey)
                .status(QuarantineStatus.QUARANTINED)
                .build();
        QuarantinedRecordEntity saved = quarantineRepository.save(entity);
        log.info("Quarantined record id={} source={} type={} issues={}",
                saved.getId(), source, type, issues == null ? 0 : issues.size());
        return saved;
    }

    @Transactional(readOnly = true)
    public Page<QuarantinedRecordEntity> findQuarantined(String source, Pageable pageable) {
        if (source == null || source.isBlank()) {
            return quarantineRepository.findByStatusOrderByCreatedAtDesc(
                    QuarantineStatus.QUARANTINED, pageable);
        }
        return quarantineRepository.findBySourceAndStatusOrderByCreatedAtDesc(
                source, QuarantineStatus.QUARANTINED, pageable);
    }

    @Transactional(readOnly = true)
    public long countByStatus(QuarantineStatus status) {
        return quarantineRepository.countByStatus(status);
    }

    @Transactional(readOnly = true)
    public Optional<QuarantinedRecordEntity> findById(Long id) {
        if (id == null) {
            return Optional.empty();
        }
        return quarantineRepository.findById(id);
    }

    /**
     * Replaces the stored validation issues after a failed replay so the row
     * always reflects the latest schema evaluation.
     */
    @Transactional
    public Optional<QuarantinedRecordEntity> updateErrors(Long id, List<ValidationIssue> issues) {
        return quarantineRepository.findById(id).map(entity -> {
            entity.setValidationErrors(
                    writeJson(issues == null ? List.of() : issues, "validation errors"));
            return quarantineRepository.save(entity);
        });
    }

    /**
     * Marks the row as successfully replayed.
     *
     * @return {@code true} when the row exists
     */
    @Transactional
    public boolean markReplayed(Long id) {
        return quarantineRepository.findById(id).map(entity -> {
            entity.setStatus(QuarantineStatus.REPLAYED);
            quarantineRepository.save(entity);
            return true;
        }).orElse(false);
    }

    /**
     * Marks the row as deliberately discarded by an operator.
     *
     * @return {@code true} when the row exists
     */
    @Transactional
    public boolean markDiscarded(Long id) {
        return quarantineRepository.findById(id).map(entity -> {
            entity.setStatus(QuarantineStatus.DISCARDED);
            quarantineRepository.save(entity);
            return true;
        }).orElse(false);
    }

    private String writeJson(Object value, String what) {
        try {
            return objectMapper.writeValueAsString(value);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Failed to serialize quarantine " + what, e);
        }
    }
}
