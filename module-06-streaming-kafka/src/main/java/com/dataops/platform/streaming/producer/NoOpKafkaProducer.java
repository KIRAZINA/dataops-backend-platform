package com.dataops.platform.streaming.producer;

import com.dataops.platform.common.model.DataRecord;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;

import java.util.concurrent.CompletableFuture;

@Service
@ConditionalOnProperty(name = "app.kafka.enabled", havingValue = "false", matchIfMissing = true)
@Slf4j
public class NoOpKafkaProducer implements KafkaProducer {

    @Override
    public CompletableFuture<Void> publish(String topic, DataRecord record) {
        log.info("Kafka disabled -> skipping publish: topic={}, key={}", topic, record.getKey());
        return CompletableFuture.completedFuture(null);
    }

    @Override
    public CompletableFuture<Void> publish(String topic, String rawJsonPayload) {
        log.info("Kafka disabled -> skipping publish: topic={}, payloadBytes={}",
                topic, rawJsonPayload == null ? 0 : rawJsonPayload.length());
        return CompletableFuture.completedFuture(null);
    }

    @Override
    public CompletableFuture<Void> publish(String topic, String rawJsonPayload, String correlationId) {
        log.info("Kafka disabled -> skipping publish: topic={}, payloadBytes={}, correlationId={}",
                topic, rawJsonPayload == null ? 0 : rawJsonPayload.length(), correlationId);
        return CompletableFuture.completedFuture(null);
    }
}
