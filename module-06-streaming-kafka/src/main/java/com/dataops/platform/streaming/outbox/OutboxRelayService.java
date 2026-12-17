package com.dataops.platform.streaming.outbox;

import com.dataops.platform.streaming.producer.KafkaProducer;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.data.domain.PageRequest;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * Polling relay that drains the {@code outbox_event} table and forwards each
 * PENDING row to Kafka.
 *
 * <h3>Delivery guarantees</h3>
 * The relay no longer assumes that handing a record to the producer means it
 * reached the broker. It dispatches every event in the locked batch to obtain a
 * {@link CompletableFuture} per event (so sends are in flight in parallel), then
 * awaits each future individually. Only a normally-completed future (broker
 * acknowledgement / no-op producer success) flips the row to {@code PUBLISHED}.
 *
 * <ul>
 *   <li>Success -&gt; row marked {@code PUBLISHED} (terminal).</li>
 *   <li>Failure/timeout + retries &lt; {@code max-retries} -&gt; row stays
 *       {@code PENDING}, {@code retries} incremented; retried on the next poll.</li>
 *   <li>Failure/timeout + retries &gt;= {@code max-retries} -&gt; row marked
 *       {@code FAILED} and {@code dataops.outbox.failed} is incremented. FAILED
 *       rows can be inspected/requeued through {@link OutboxController}.</li>
 * </ul>
 *
 * <p>Each event is handled independently: one failed event never prevents the
 * other events in the same batch from being marked {@code PUBLISHED}.
 *
 * <p>Each batch is processed inside a single {@code @Transactional} so the
 * SELECT FOR UPDATE SKIP LOCKED locks and the subsequent status updates commit
 * together. The skip-locked pessimistic lock on
 * {@link OutboxRepository#findBatchForUpdate} lets multiple relay replicas drain
 * the outbox in parallel: rows locked by another in-flight batch are skipped
 * instead of blocking the poller, which prevents both duplicate publishes and
 * lock contention between replicas.
 *
 * <h3>Disabling</h3>
 * The service is gated on {@code app.kafka.enabled=true}. When the property
 * is {@code false} (the default in dev/test) the bean isn't wired and the
 * scheduled poll never fires — {@code NoOpKafkaProducer} handles the
 * downstream side, while {@code IngestionService} skips the outbox write
 * entirely (its {@code OutboxRepository} dependency is also absent).
 */
@Service
@ConditionalOnProperty(name = "app.kafka.enabled", havingValue = "true")
@Slf4j
public class OutboxRelayService {

    static final int BATCH_SIZE = 100;
    static final String RAW_INGEST_TOPIC = "dataops-raw-ingest";

    @Value("${app.kafka.outbox.publish-timeout-ms:5000}")
    private long publishTimeoutMs = 5_000L;

    @Value("${app.kafka.outbox.max-retries:3}")
    private int maxRetries = 3;

    private OutboxRepository outboxRepository;
    private KafkaProducer kafkaProducer;

    /**
     * Required by CGLIB proxying for {@code @Transactional}. Spring subclassing
     * needs a no-arg constructor; dependencies are injected via
     * {@link #OutboxRelayService(OutboxRepository, KafkaProducer)}.
     */
    protected OutboxRelayService() {
    }

    @Autowired(required = false)
    private MeterRegistry meterRegistry;

    @Autowired(required = false)
    private ObjectMapper objectMapper;

    @Autowired
    public OutboxRelayService(OutboxRepository outboxRepository, KafkaProducer kafkaProducer) {
        this.outboxRepository = outboxRepository;
        this.kafkaProducer = kafkaProducer;
    }

    /**
     * Full constructor for testing / explicit wiring.
     */
    public OutboxRelayService(OutboxRepository outboxRepository, KafkaProducer kafkaProducer,
                              MeterRegistry meterRegistry, ObjectMapper objectMapper) {
        this.outboxRepository = outboxRepository;
        this.kafkaProducer = kafkaProducer;
        this.meterRegistry = meterRegistry;
        this.objectMapper = objectMapper;
    }

    /**
     * Pull the next batch of PENDING rows, dispatch all publishes, await each
     * broker acknowledgement, and update status. Public for direct invocation
     * from tests.
     */
    @Scheduled(fixedDelay = 1000)
    @Transactional
    public void processOutbox() {
        List<OutboxEvent> events = outboxRepository.findBatchForUpdate(
                OutboxStatus.PENDING, PageRequest.of(0, BATCH_SIZE));
        if (events.isEmpty()) {
            return;
        }
        log.debug("Outbox relay picked up {} PENDING events", events.size());

        // Phase 1: dispatch every event so that sends are in flight in parallel.
        List<InFlightPublish> inFlight = new ArrayList<>(events.size());
        for (OutboxEvent event : events) {
            try {
                String correlationId = event.getCorrelationId();
                CompletableFuture<Void> future = (correlationId == null || correlationId.isBlank())
                        ? kafkaProducer.publish(RAW_INGEST_TOPIC, event.getPayload())
                        : kafkaProducer.publish(RAW_INGEST_TOPIC, event.getPayload(), correlationId);
                if (future == null) {
                    throw new IllegalStateException(
                            "KafkaProducer.publish returned a null future");
                }
                inFlight.add(new InFlightPublish(event, future));
            } catch (Exception e) {
                // Synchronous failure before a future existed (e.g. producer
                // rejected the payload outright). Handle it like an async failure.
                handlePublishFailure(event, e, null);
            }
        }

        // Phase 2: await each acknowledgement independently. A failure for one
        // event must not prevent the others from being marked PUBLISHED.
        for (InFlightPublish pending : inFlight) {
            try {
                pending.future().get(publishTimeoutMs, TimeUnit.MILLISECONDS);
                pending.event().setStatus(OutboxStatus.PUBLISHED);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                handlePublishFailure(pending.event(), e, "interrupted");
            } catch (ExecutionException e) {
                Throwable cause = e.getCause() != null ? e.getCause() : e;
                handlePublishFailure(pending.event(), cause, null);
            } catch (TimeoutException e) {
                handlePublishFailure(pending.event(), e, "timed out");
            }
        }
        // Spring's @Transactional flushes dirty entities at method exit.
    }

    /**
     * Trivial retention cleanup (Phase 7 §5: deliberately minimal, no UI/API).
     * Deletes terminal {@code PUBLISHED} rows older than 7 days so the outbox
     * table stays bounded. Runs hourly; {@code FAILED} rows are never
     * auto-deleted — they await operator review.
     */
    @Scheduled(fixedDelay = 3_600_000)
    @Transactional
    public void purgePublishedEvents() {
        outboxRepository.deleteOlderThan(
                OutboxStatus.PUBLISHED, java.time.LocalDateTime.now().minusDays(7));
    }

    /**
     * Apply the retry policy for one event. Keeps the event {@code PENDING} and
     * increments {@code retries} until the configured maximum is reached, at
     * which point it becomes {@code FAILED} (terminal until an operator requeues
     * it). {@code failureDetail} is an optional human-readable reason used in logs.
     */
    private void handlePublishFailure(OutboxEvent event, Throwable cause, String failureDetail) {
        int newRetries = event.getRetries() + 1;
        event.setRetries(newRetries);
        String reason = cause.getMessage() != null
                ? cause.getMessage()
                : cause.getClass().getSimpleName();
        String detail = failureDetail != null ? failureDetail + " (" + reason + ")" : reason;
        if (newRetries >= maxRetries) {
            event.setStatus(OutboxStatus.FAILED);
            incrementFailureMetric(event);
            log.error("Outbox event id={} aggregate={} type={} FAILED after {} retries: {}",
                    event.getId(), event.getAggregateId(), event.getEventType(),
                    newRetries, detail, cause);
        } else {
            log.warn("Outbox event id={} aggregate={} publish failed (attempt {}/{}): {}",
                    event.getId(), event.getAggregateId(),
                    newRetries, maxRetries, detail);
        }
    }

    private void incrementFailureMetric(OutboxEvent event) {
        if (meterRegistry == null) {
            return;
        }
        Counter.builder("dataops.outbox.failed")
                .description("Outbox events that exhausted retries and moved to FAILED status")
                .tag("eventType", event.getEventType())
                .register(meterRegistry)
                .increment();
    }

    private record InFlightPublish(OutboxEvent event, CompletableFuture<Void> future) {
    }
}
