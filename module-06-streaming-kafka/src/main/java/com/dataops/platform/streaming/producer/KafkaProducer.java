// src/main/java/com/dataops/platform/streaming/producer/KafkaProducer.java
package com.dataops.platform.streaming.producer;

import com.dataops.platform.common.model.DataRecord;

import java.util.concurrent.CompletableFuture;

public interface KafkaProducer {

    /**
     * Publish a record to {@code topic}.
     *
     * @return a future that completes normally once the broker acknowledges the
     *         send, or completes exceptionally if the send fails. Callers that
     *         need delivery guarantees must await it.
     */
    CompletableFuture<Void> publish(String topic, DataRecord record);

    /**
     * Publish a pre-serialized JSON payload (the outbox relay path).
     * The payload is the JSON form of a {@link DataRecord}; implementations
     * deserialize it back and delegate to {@link #publish(String, DataRecord)}.
     */
    CompletableFuture<Void> publish(String topic, String rawJsonPayload);

    /**
     * Publish a pre-serialized JSON payload while carrying the originating
     * request's correlation id. Implementations that can attach Kafka headers
     * should add {@code X-Request-ID}; the default keeps older producers
     * source-compatible by dropping the correlation id.
     */
    default CompletableFuture<Void> publish(String topic, String rawJsonPayload, String correlationId) {
        return publish(topic, rawJsonPayload);
    }
}
