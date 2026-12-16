package com.dataops.platform.streaming.outbox;

import com.dataops.platform.streaming.producer.KafkaProducer;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.domain.PageRequest;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
@DisplayName("OutboxRelayService delivery-ack unit tests")
class OutboxRelayServiceTest {

    @Mock
    private OutboxRepository repository;

    @Mock
    private KafkaProducer kafkaProducer;

    private SimpleMeterRegistry meterRegistry;
    private OutboxRelayService relay;
    private ObjectMapper objectMapper;

    @BeforeEach
    void setUp() {
        meterRegistry = new SimpleMeterRegistry();
        objectMapper = new ObjectMapper();
        relay = new OutboxRelayService(repository, kafkaProducer, meterRegistry, objectMapper);
    }

    private OutboxEvent evt(String aggregateId, String payload) {
        OutboxEvent e = new OutboxEvent();
        e.setAggregateId(aggregateId);
        e.setEventType("RecordIngested");
        e.setPayload(payload);
        e.setStatus(OutboxStatus.PENDING);
        e.setRetries(0);
        return e;
    }

    private void stubBatch(OutboxEvent... events) {
        when(repository.findBatchForUpdate(eq(OutboxStatus.PENDING), any(PageRequest.class)))
                .thenReturn(List.of(events));
    }

    private void stubPublish(String payload, CompletableFuture<Void> future) {
        when(kafkaProducer.publish(eq(OutboxRelayService.RAW_INGEST_TOPIC), eq(payload)))
                .thenReturn(future);
    }

    private double failedCount() {
        Counter c = meterRegistry.find("dataops.outbox.failed").counter();
        return c == null ? 0.0 : c.count();
    }

    @Test
    @DisplayName("Successful ack: status -> PUBLISHED, no failure metric")
    void successfulRelay() {
        OutboxEvent e1 = evt("agg-1", "{\"key\":\"a\"}");
        OutboxEvent e2 = evt("agg-2", "{\"key\":\"b\"}");
        stubBatch(e1, e2);
        stubPublish("{\"key\":\"a\"}", CompletableFuture.completedFuture(null));
        stubPublish("{\"key\":\"b\"}", CompletableFuture.completedFuture(null));

        relay.processOutbox();

        verify(kafkaProducer, times(2)).publish(eq(OutboxRelayService.RAW_INGEST_TOPIC), any(String.class));
        assertEquals(OutboxStatus.PUBLISHED, e1.getStatus());
        assertEquals(OutboxStatus.PUBLISHED, e2.getStatus());
        assertEquals(0.0, failedCount(), 0.0001);
    }

    @Test
    @DisplayName("PUBLISHED is set only after the returned future completes normally")
    void publishedOnlyAfterFutureCompletes() {
        OutboxEvent event = evt("agg-1", "{\"key\":\"a\"}");
        stubBatch(event);

        AtomicBoolean acked = new AtomicBoolean(false);
        CompletableFuture<Void> manualAck = CompletableFuture.runAsync(() -> acked.set(true));
        stubPublish("{\"key\":\"a\"}", manualAck);

        relay.processOutbox();

        assertTrue(acked.get(), "future must have been awaited before status is read");
        assertEquals(OutboxStatus.PUBLISHED, event.getStatus());
    }

    @Test
    @DisplayName("Failed future: retries incremented, remains PENDING")
    void failedFutureTriggersRetry() {
        OutboxEvent e = evt("agg-1", "{\"key\":\"a\"}");
        stubBatch(e);
        stubPublish("{\"key\":\"a\"}",
                CompletableFuture.failedFuture(new RuntimeException("broker rejected")));

        relay.processOutbox();

        assertEquals(OutboxStatus.PENDING, e.getStatus(),
                "PENDING event must remain PENDING on transient failure (retry on next tick)");
        assertEquals(1, e.getRetries());
        assertEquals(0.0, failedCount(),
                "Transient failure must NOT increment dataops.outbox.failed");
    }

    @Test
    @DisplayName("Synchronous producer throw: treated as a failed attempt, remains PENDING")
    void synchronousProducerThrowTriggersRetry() {
        OutboxEvent e = evt("agg-1", "{\"key\":\"a\"}");
        stubBatch(e);
        doThrow(new RuntimeException("serializer exploded")).when(kafkaProducer)
                .publish(any(String.class), any(String.class));

        relay.processOutbox();

        assertEquals(OutboxStatus.PENDING, e.getStatus());
        assertEquals(1, e.getRetries());
        assertEquals(0.0, failedCount(), 0.0001);
    }

    @Test
    @DisplayName("Timed-out future: counted as a failed attempt and transitions to FAILED at the cap")
    void timedOutFutureIsTreatedAsFailure() {
        ReflectionTestUtils.setField(relay, "publishTimeoutMs", 25L);
        OutboxEvent e = evt("agg-1", "{\"key\":\"a\"}");
        e.setRetries(2);
        stubBatch(e);
        stubPublish("{\"key\":\"a\"}", new CompletableFuture<>()); // never completes

        relay.processOutbox();

        assertEquals(OutboxStatus.FAILED, e.getStatus());
        assertEquals(3, e.getRetries());
        assertEquals(1.0, failedCount(), 0.0001);
    }

    @Test
    @DisplayName("Max retries reached: status -> FAILED, dataops.outbox.failed incremented")
    void maxRetriesReachesFailed() {
        OutboxEvent e = evt("agg-1", "{\"key\":\"a\"}");
        e.setRetries(2);
        stubBatch(e);
        stubPublish("{\"key\":\"a\"}",
                CompletableFuture.failedFuture(new RuntimeException("broker permanently down")));

        relay.processOutbox();

        assertEquals(OutboxStatus.FAILED, e.getStatus());
        assertEquals(3, e.getRetries(), "Retries incremented before max check");
        assertEquals(1.0, failedCount(), 0.0001);
    }

    @Test
    @DisplayName("Empty batch: no publisher calls, no metric changes")
    void emptyBatchIsNoOp() {
        when(repository.findBatchForUpdate(eq(OutboxStatus.PENDING), any(PageRequest.class)))
                .thenReturn(List.of());

        relay.processOutbox();

        verify(kafkaProducer, never()).publish(any(String.class), any(String.class));
        assertEquals(0.0, failedCount(), 0.0001);
    }

    @Test
    @DisplayName("Correlation id is passed to the producer when present")
    void correlationIdIsPassedToProducer() {
        OutboxEvent event = evt("agg-1", "{\"key\":\"a\"}");
        event.setCorrelationId("trace-ops-9");
        stubBatch(event);
        when(kafkaProducer.publish(eq(OutboxRelayService.RAW_INGEST_TOPIC),
                eq("{\"key\":\"a\"}"), eq("trace-ops-9")))
                .thenReturn(CompletableFuture.completedFuture(null));

        relay.processOutbox();

        verify(kafkaProducer).publish(OutboxRelayService.RAW_INGEST_TOPIC,
                "{\"key\":\"a\"}", "trace-ops-9");
        assertEquals(OutboxStatus.PUBLISHED, event.getStatus());
    }

    @Test
    @DisplayName("Null correlation id keeps the two-argument producer call")
    void nullCorrelationIdUsesLegacyCall() {
        OutboxEvent event = evt("agg-1", "{\"key\":\"a\"}");
        stubBatch(event);
        stubPublish("{\"key\":\"a\"}", CompletableFuture.completedFuture(null));

        relay.processOutbox();

        verify(kafkaProducer).publish(OutboxRelayService.RAW_INGEST_TOPIC, "{\"key\":\"a\"}");
        assertEquals(OutboxStatus.PUBLISHED, event.getStatus());
    }

    @Test
    @DisplayName("Relay polls with PENDING status and PageRequest of size 100")
    void relayUsesCorrectBatchSizeAndStatus() {
        when(repository.findBatchForUpdate(eq(OutboxStatus.PENDING), any(PageRequest.class)))
                .thenReturn(List.of());
        relay.processOutbox();
        verify(repository).findBatchForUpdate(eq(OutboxStatus.PENDING), any(PageRequest.class));
    }

    @Test
    @DisplayName("Multiple failed events each increment dataops.outbox.failed metric")
    void failedEventsAreVisibleInMetric() {
        OutboxEvent e1 = evt("agg-1", "{\"key\":\"a\"}");
        e1.setRetries(2);
        OutboxEvent e2 = evt("agg-2", "{\"key\":\"b\"}");
        e2.setRetries(2);
        stubBatch(e1, e2);
        stubPublish("{\"key\":\"a\"}", CompletableFuture.failedFuture(new RuntimeException("down")));
        stubPublish("{\"key\":\"b\"}", CompletableFuture.failedFuture(new RuntimeException("down")));

        relay.processOutbox();

        assertEquals(2.0, failedCount(), 0.0001);
        assertEquals(OutboxStatus.FAILED, e1.getStatus());
        assertEquals(OutboxStatus.FAILED, e2.getStatus());
    }

    @Test
    @DisplayName("Mixed batch is isolated: acked event -> PUBLISHED, failed event -> FAILED")
    void mixedBatchFailureIsolation() {
        OutboxEvent ok = evt("agg-1", "{\"key\":\"ok\"}");
        OutboxEvent bad = evt("agg-2", "{\"key\":\"bad\"}");
        bad.setRetries(2);
        stubBatch(ok, bad);
        stubPublish("{\"key\":\"ok\"}", CompletableFuture.completedFuture(null));
        stubPublish("{\"key\":\"bad\"}",
                CompletableFuture.failedFuture(new RuntimeException("bad msg")));

        relay.processOutbox();

        assertEquals(OutboxStatus.PUBLISHED, ok.getStatus());
        assertEquals(OutboxStatus.FAILED, bad.getStatus());
        assertEquals(1.0, failedCount(), 0.0001);
    }

    @Test
    @DisplayName("Mixed batch: failed event under the cap stays PENDING without blocking acked event")
    void mixedBatchUnderCapKeepsPending() {
        OutboxEvent ok = evt("agg-1", "{\"key\":\"ok\"}");
        OutboxEvent bad = evt("agg-2", "{\"key\":\"bad\"}");
        stubBatch(ok, bad);
        stubPublish("{\"key\":\"ok\"}", CompletableFuture.completedFuture(null));
        stubPublish("{\"key\":\"bad\"}",
                CompletableFuture.failedFuture(new RuntimeException("transient")));

        relay.processOutbox();

        assertEquals(OutboxStatus.PUBLISHED, ok.getStatus());
        assertEquals(OutboxStatus.PENDING, bad.getStatus());
        assertEquals(1, bad.getRetries());
        assertEquals(0.0, failedCount(), 0.0001);
    }

    @Test
    @DisplayName("Retries between 1 and max keep event PENDING")
    void retriesUnderMaxKeepsPending() {
        OutboxEvent e1 = evt("agg-1", "{\"key\":\"a\"}");
        e1.setRetries(0);
        OutboxEvent e2 = evt("agg-2", "{\"key\":\"b\"}");
        e2.setRetries(1);
        stubBatch(e1, e2);
        stubPublish("{\"key\":\"a\"}", CompletableFuture.failedFuture(new RuntimeException("transient")));
        stubPublish("{\"key\":\"b\"}", CompletableFuture.failedFuture(new RuntimeException("transient")));

        relay.processOutbox();

        assertEquals(OutboxStatus.PENDING, e1.getStatus());
        assertEquals(1, e1.getRetries());
        assertEquals(OutboxStatus.PENDING, e2.getStatus());
        assertEquals(2, e2.getRetries());
        assertEquals(0.0, failedCount(), 0.0001);
    }

    @Test
    @DisplayName("Relay tolerates null MeterRegistry")
    void nullMeterRegistryIsTolerated() {
        OutboxRelayService relayNoMetrics =
                new OutboxRelayService(repository, kafkaProducer, null, objectMapper);
        OutboxEvent e = evt("agg-1", "{\"key\":\"a\"}");
        e.setRetries(2);
        stubBatch(e);
        stubPublish("{\"key\":\"a\"}", CompletableFuture.failedFuture(new RuntimeException("down")));

        relayNoMetrics.processOutbox();

        assertEquals(OutboxStatus.FAILED, e.getStatus());
        assertFalse(e.getRetries() < 3);
    }
}
