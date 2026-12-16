package com.dataops.platform.streaming.producer;

import com.dataops.platform.common.model.DataRecord;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.support.SendResult;

import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.clients.producer.RecordMetadata;
import org.apache.kafka.common.header.Header;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.support.SendResult;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
@DisplayName("KafkaDataProducer delivery-future unit tests")
class KafkaDataProducerTest {

    @Mock
    @SuppressWarnings("unchecked")
    private KafkaTemplate<String, DataRecord> kafkaTemplate;

    private SimpleMeterRegistry meterRegistry;
    private KafkaDataProducer producer;

    @BeforeEach
    void setUp() {
        meterRegistry = new SimpleMeterRegistry();
        producer = new KafkaDataProducer(kafkaTemplate, meterRegistry);
    }

    private DataRecord record(String key) {
        return DataRecord.builder()
                .key(key)
                .source("api")
                .type("JSON")
                .payload(Map.of("v", 1))
                .timestamp(Instant.now())
                .build();
    }

    private double countFor(String name) {
        Counter c = meterRegistry.find(name).counter();
        return c == null ? 0.0 : c.count();
    }

    /**
     * Build a fully-stubbed {@link SendResult} with non-null metadata so the
     * producer's success log path ({@code result.getRecordMetadata().offset()})
     * doesn't NPE.
     */
    private SendResult<String, DataRecord> stubSendResult() {
        SendResult<String, DataRecord> result = mock(SendResult.class);
        when(result.getRecordMetadata()).thenReturn(
                new RecordMetadata(null, 0, 0, 0L, 0L, 0, 0));
        return result;
    }

    @Test
    @DisplayName("Broker ack: returned future completes normally and kafka.records.published increments")
    void successfulPublishReturnsCompletedFuture() throws Exception {
        SendResult<String, DataRecord> result = stubSendResult();
        when(kafkaTemplate.send(eq("topic-x"), eq("k1"), any(DataRecord.class)))
                .thenReturn(CompletableFuture.completedFuture(result));
        DataRecord record = record("k1");

        CompletableFuture<Void> future = producer.publish("topic-x", record);

        assertNotNull(future, "publish must return a future");
        assertTrue(future.isDone(), "already-acked send future must be complete");
        assertFalse(future.isCompletedExceptionally(), "ack must complete normally");
        assertNull(future.get(), "successful future yields null");        verify(kafkaTemplate).send(eq("topic-x"), eq("k1"), eq(record));
        assertEquals(1.0, countFor("kafka.records.published"), 0.0001);
        assertEquals(0.0, countFor("kafka.records.failed"), 0.0001);
    }

    @Test
    @DisplayName("Async broker failure: returned future completes exceptionally and is counted")
    void asynchronousBrokerFailureCompletesExceptionally() {
        RuntimeException failure = new RuntimeException("kafka async failure");
        when(kafkaTemplate.send(any(String.class), any(String.class), any(DataRecord.class)))
                .thenReturn(CompletableFuture.failedFuture(failure));

        CompletableFuture<Void> future = producer.publish("topic-x", record("k3"));

        assertTrue(future.isCompletedExceptionally(),
                "broker rejection must surface through the returned future");
        ExecutionException thrown = assertThrows(ExecutionException.class, future::get);
        assertEquals(failure, thrown.getCause());
        assertEquals(1.0, countFor("kafka.records.failed"), 0.0001);
        assertEquals(0.0, countFor("kafka.records.published"), 0.0001);
    }

    @Test
    @DisplayName("Synchronous KafkaTemplate.send() throw: converted to an exceptionally-completed future")
    void synchronousFailureIsReturnedAsFailedFuture() {
        RuntimeException failure = new RuntimeException("kafka broker down");
        when(kafkaTemplate.send(any(String.class), any(String.class), any(DataRecord.class)))
                .thenThrow(failure);

        CompletableFuture<Void> future = producer.publish("topic-x", record("k2"));

        assertTrue(future.isCompletedExceptionally(),
                "synchronous failure must not be swallowed or thrown; it must ride the future");
        ExecutionException thrown = assertThrows(ExecutionException.class, future::get);
        assertEquals(failure, thrown.getCause());
        assertEquals(1.0, countFor("kafka.records.failed"), 0.0001);
    }

    @Test
    @DisplayName("Raw JSON payload is deserialized, delegated, and returns the send future")
    void rawJsonPayloadDelegatesAndReturnsFuture() {
        SendResult<String, DataRecord> result = stubSendResult();
        when(kafkaTemplate.send(eq("topic-x"), eq("raw"), any(DataRecord.class)))
                .thenReturn(CompletableFuture.completedFuture(result));
        String json = "{\"id\":\"raw\",\"source\":\"api\",\"type\":\"JSON\",\"data\":{\"v\":1}}";

        CompletableFuture<Void> future = producer.publish("topic-x", json);

        assertFalse(future.isCompletedExceptionally());
        verify(kafkaTemplate).send(eq("topic-x"), eq("raw"), any(DataRecord.class));
    }

    @Test
    @DisplayName("Invalid raw JSON payload completes exceptionally instead of throwing")
    void invalidRawJsonPayloadCompletesExceptionally() {
        CompletableFuture<Void> future = producer.publish("topic-x", "not-json");

        assertTrue(future.isCompletedExceptionally());
        assertEquals(1.0, countFor("kafka.records.failed"), 0.0001);
    }

    @Test
    @DisplayName("Blank raw JSON payload completes exceptionally instead of throwing")
    void blankRawJsonPayloadCompletesExceptionally() {
        CompletableFuture<Void> future = producer.publish("topic-x", "   ");

        assertTrue(future.isCompletedExceptionally());
    }

    @Test
    @DisplayName("Mixed ack and failure produce independent futures and counters")
    void mixedOutcomesProduceIndependentCounters() {
        SendResult<String, DataRecord> result = stubSendResult();
        DataRecord ok = record("ok");
        DataRecord bad = record("bad");
        when(kafkaTemplate.send(eq("topic-x"), eq("ok"), eq(ok)))
                .thenReturn(CompletableFuture.completedFuture(result));
        when(kafkaTemplate.send(eq("topic-x"), eq("bad"), eq(bad)))
                .thenReturn(CompletableFuture.failedFuture(new RuntimeException("nope")));

        CompletableFuture<Void> okFuture = producer.publish("topic-x", ok);
        CompletableFuture<Void> badFuture = producer.publish("topic-x", bad);

        assertFalse(okFuture.isCompletedExceptionally());
        assertTrue(badFuture.isCompletedExceptionally());
        assertEquals(1.0, countFor("kafka.records.published"), 0.0001);
        assertEquals(1.0, countFor("kafka.records.failed"), 0.0001);
    }

    @Test
    @DisplayName("Producer works without a MeterRegistry wired (no NPE)")
    void noMeterRegistryIsTolerated() throws Exception {
        KafkaDataProducer producerNoMetrics = new KafkaDataProducer(kafkaTemplate);
        SendResult<String, DataRecord> result = stubSendResult();
        when(kafkaTemplate.send(any(String.class), any(String.class), any(DataRecord.class)))
                .thenReturn(CompletableFuture.completedFuture(result));

        CompletableFuture<Void> first = producerNoMetrics.publish("topic-x", record("nom"));
        CompletableFuture<Void> second = producerNoMetrics.publish("topic-x", record("nom2"));

        assertFalse(first.isCompletedExceptionally());
        assertFalse(second.isCompletedExceptionally());
    }

    @Test
    @DisplayName("Counter tags include topic and reason for filtering by metric labels")
    void counterTagsIncludeTopicAndReason() {
        SendResult<String, DataRecord> result = stubSendResult();
        when(kafkaTemplate.send(any(String.class), any(String.class), any(DataRecord.class)))
                .thenReturn(CompletableFuture.completedFuture(result));

        producer.publish("topic-orders", record("tagged"));

        Counter counter = meterRegistry.find("kafka.records.published")
                .tag("topic", "topic-orders").counter();
        assertNotNull(counter, "Counter must be registered with topic tag");
        assertEquals(1.0, counter.count(), 0.0001);
        Counter tagged = meterRegistry.find("kafka.records.published")
                .tag("reason", "success").counter();
        assertNotNull(tagged, "Counter must be registered with reason tag");
    }

    @Test
    @DisplayName("Correlation id is attached as the X-Request-ID Kafka header")
    @SuppressWarnings({"unchecked", "rawtypes"})
    void correlationIdIsAttachedAsHeader() throws Exception {
        SendResult<String, DataRecord> result = stubSendResult();
        when(kafkaTemplate.send(any(ProducerRecord.class)))
                .thenReturn(CompletableFuture.completedFuture(result));
        String json = "{\"id\":\"raw\",\"source\":\"api\",\"type\":\"JSON\",\"data\":{\"v\":1}}";

        CompletableFuture<Void> future = producer.publish("topic-x", json, "trace-7");

        assertFalse(future.isCompletedExceptionally());

        ArgumentCaptor<ProducerRecord> captor = ArgumentCaptor.forClass(ProducerRecord.class);
        verify(kafkaTemplate).send(captor.capture());
        ProducerRecord<String, DataRecord> sent = captor.getValue();
        assertEquals("topic-x", sent.topic());
        assertEquals("raw", sent.key());

        Header header = sent.headers().lastHeader(KafkaDataProducer.CORRELATION_ID_HEADER);
        assertNotNull(header, "X-Request-ID header must be present when a correlation id is supplied");
        assertArrayEquals("trace-7".getBytes(StandardCharsets.UTF_8), header.value());
    }

    @Test
    @DisplayName("No correlation id keeps the plain topic/key/value send path (no headers)")
    void noCorrelationIdUsesPlainSend() {
        SendResult<String, DataRecord> result = stubSendResult();
        when(kafkaTemplate.send(eq("topic-x"), eq("plain"), any(DataRecord.class)))
                .thenReturn(CompletableFuture.completedFuture(result));

        producer.publish("topic-x", record("plain"));

        verify(kafkaTemplate).send(eq("topic-x"), eq("plain"), any(DataRecord.class));
    }
}
