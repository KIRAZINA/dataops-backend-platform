package com.dataops.platform.streaming.producer;

import com.dataops.platform.common.model.DataRecord;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import lombok.extern.slf4j.Slf4j;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.support.SendResult;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.util.concurrent.CompletableFuture;

/**
 * Kafka publish path for ingested records.
 *
 * <h3>Delivery contract</h3>
 *
 * {@link #publish(String, DataRecord)} now <em>returns</em> the future that
 * Spring Kafka completes when the broker acknowledges the send (or completes
 * exceptionally when it rejects it). The {@link CompletableFuture} is the
 * delivery signal used by the transactional outbox relay to decide whether a
 * row may be marked {@code PUBLISHED}. Synchronous failures thrown by
 * {@link KafkaTemplate#send} are converted into an exceptionally-completed
 * future so callers see a single, uniform failure channel.
 *
 * <p>Observability is still attached via {@code whenComplete}: every outcome
 * increments {@code kafka.records.published} or {@code kafka.records.failed}.
 * Attaching a callback to a future does not swallow its exception — the
 * returned future still completes exceptionally, so the relay can react.
 *
 * <p>For the disabled case (no Kafka producer wired), see {@link NoOpKafkaProducer}.
 */
@Service
@ConditionalOnProperty(name = "app.kafka.enabled", havingValue = "true", matchIfMissing = false)
@Slf4j
public class KafkaDataProducer implements KafkaProducer {

    /** Kafka record header carrying the originating HTTP correlation id. */
    public static final String CORRELATION_ID_HEADER = "X-Request-ID";

    private KafkaTemplate<String, DataRecord> kafkaTemplate;

    /**
     * Required by CGLIB proxying in Spring contexts.
     */
    protected KafkaDataProducer() {
    }

    /**
     * Optional — present in production with the monolith's Prometheus wiring,
     * absent in standalone module-06 tests and minimal deployments. Producer
     * tolerates the absence (publish still succeeds, just no metric increments).
     */
    @Autowired(required = false)
    private MeterRegistry meterRegistry;

    @Autowired(required = false)
    private ObjectMapper objectMapper;

    @Autowired
    public KafkaDataProducer(KafkaTemplate<String, DataRecord> kafkaTemplate) {
        this.kafkaTemplate = kafkaTemplate;
    }

    /**
     * Test/diagnostic constructor allowing the meterRegistry to be injected
     * directly rather than relying on Spring autowiring. Used by
     * {@code KafkaDataProducerTest}.
     */
    public KafkaDataProducer(KafkaTemplate<String, DataRecord> kafkaTemplate, MeterRegistry meterRegistry) {
        this.kafkaTemplate = kafkaTemplate;
        this.meterRegistry = meterRegistry;
    }

    @Override
    public CompletableFuture<Void> publish(String topic, DataRecord record) {
        return publishRecord(topic, record, null);
    }

    /**
     * Publish a record with its originating correlation id attached as the
     * {@code X-Request-ID} Kafka header.
     */
    private CompletableFuture<Void> publishRecord(String topic, DataRecord record, String correlationId) {
        CompletableFuture<SendResult<String, DataRecord>> sendFuture;
        try {
            sendFuture = send(topic, record, correlationId);
        } catch (Exception e) {
            // Synchronous failure from KafkaTemplate.send() (e.g. serializer bug,
            // metadata lookup failure before the send is handed off). Surface it
            // through the returned future so the outbox relay can retry/dead-letter.
            log.error("Synchronous Kafka publish failure: topic={}, key={}, error={}",
                    topic, record.getKey(), e.getMessage(), e);
            recordOutcome("kafka.records.failed", topic, "sync_error");
            return CompletableFuture.failedFuture(e);
        }

        if (sendFuture == null) {
            IllegalStateException nullFuture =
                    new IllegalStateException("KafkaTemplate.send returned a null future");
            log.error("Synchronous Kafka publish failure: topic={}, key={}, error={}",
                    topic, record.getKey(), nullFuture.getMessage(), nullFuture);
            recordOutcome("kafka.records.failed", topic, "sync_error");
            return CompletableFuture.failedFuture(nullFuture);
        }

        return sendFuture
                .whenComplete((result, ex) -> {
                    if (ex == null) {
                        log.info("Published to Kafka -> topic={}, key={}, offset={}, correlationId={}",
                                topic, record.getKey(), result.getRecordMetadata().offset(), correlationId);
                        recordOutcome("kafka.records.published", topic, "success");
                    } else {
                        log.error("Failed to publish to Kafka: topic={}, key={}, correlationId={}, error={}",
                                topic, record.getKey(), correlationId, ex.getMessage(), ex);
                        recordOutcome("kafka.records.failed", topic, "async_error");
                    }
                })
                .thenApply(result -> (Void) null);
    }

    private CompletableFuture<SendResult<String, DataRecord>> send(String topic, DataRecord record,
                                                                   String correlationId) {
        if (correlationId == null || correlationId.isBlank()) {
            return kafkaTemplate.send(topic, record.getKey(), record);
        }
        ProducerRecord<String, DataRecord> producerRecord =
                new ProducerRecord<>(topic, null, record.getKey(), record);
        producerRecord.headers().add(CORRELATION_ID_HEADER,
                correlationId.getBytes(StandardCharsets.UTF_8));
        return kafkaTemplate.send(producerRecord);
    }

    /**
     * Outbox relay path: the payload is the JSON form of a {@link DataRecord}
     * (written by {@code IngestionService}). Deserialized back and delegated to
     * {@link #publish(String, DataRecord)} so the single
     * {@code KafkaTemplate<String, DataRecord>} stays the only wire type.
     * Deserialization failures are returned as an exceptionally-completed
     * future so the relay can retry / dead-letter.
     */
    @Override
    public CompletableFuture<Void> publish(String topic, String rawJsonPayload) {
        return publish(topic, rawJsonPayload, null);
    }

    @Override
    public CompletableFuture<Void> publish(String topic, String rawJsonPayload, String correlationId) {
        if (rawJsonPayload == null || rawJsonPayload.isBlank()) {
            return CompletableFuture.failedFuture(
                    new IllegalArgumentException("Outbox payload must not be blank"));
        }
        DataRecord record;
        try {
            ObjectMapper mapper = objectMapper != null ? objectMapper : new ObjectMapper();
            record = mapper.readValue(rawJsonPayload, DataRecord.class);
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            log.error("Outbox payload is not valid DataRecord JSON: topic={}, error={}",
                    topic, e.getMessage(), e);
            recordOutcome("kafka.records.failed", topic, "bad_payload");
            return CompletableFuture.failedFuture(
                    new IllegalArgumentException("Outbox payload is not valid DataRecord JSON", e));
        }
        return publishRecord(topic, record, correlationId);
    }

    private void recordOutcome(String metric, String topic, String reason) {
        if (meterRegistry != null) {
            Counter.builder(metric)
                    .description("Kafka publish outcomes for ingested records")
                    .tag("topic", topic)
                    .tag("reason", reason)
                    .register(meterRegistry)
                    .increment();
        }
    }
}
