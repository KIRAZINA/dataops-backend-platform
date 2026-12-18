package com.dataops.platform.monolith;

import com.dataops.platform.monolith.DataOpsMonolithApplication;
import com.dataops.platform.streaming.outbox.OutboxEvent;
import com.dataops.platform.streaming.outbox.OutboxRepository;
import com.dataops.platform.streaming.outbox.OutboxStatus;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.ConsumerRecords;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.common.header.Header;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.data.domain.PageRequest;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.kafka.KafkaContainer;
import org.testcontainers.utility.DockerImageName;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Properties;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * End-to-end integration test for the transactional outbox &rarr; Kafka path.
 *
 * <p>Flow exercised:
 * <ol>
 *   <li>{@code POST /api/v1/ingest/json} persists a {@code PersistedRecord} and a linked
 *       {@code OutboxEvent} row ({@code PENDING}) in one transaction.</li>
 *   <li>The scheduled {@link com.dataops.platform.streaming.outbox.OutboxRelayService}
 *       picks up the row, publishes it to the {@code dataops-raw-ingest} topic, and flips
 *       the row to {@code PUBLISHED}.</li>
 *   <li>A raw {@link KafkaConsumer} reads the message from the topic and the test asserts
 *       the published JSON record matches the ingested payload and key.</li>
 * </ol>
 *
 * <p>Docker-gated like {@link MonolithIntegrationTest}: enable with
 * {@code -DrunDockerIT=true}. Without it the class is skipped so builds without Docker
 * (or without a broker) do not fail. Kafka runs in KRaft mode (no Zookeeper).
 */
@Testcontainers
@EnabledIfSystemProperty(named = "runDockerIT", matches = "true")
@SpringBootTest(
        classes = DataOpsMonolithApplication.class,
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
                "spring.jpa.hibernate.ddl-auto=validate",
                "spring.jpa.properties.hibernate.format_sql=false",
                "spring.flyway.enabled=true",
                "spring.flyway.validate-on-migrate=true",
                "app.kafka.enabled=true",
                "app.kafka.outbox.publish-timeout-ms=5000",
                "spring.kafka.producer.key-serializer=org.apache.kafka.common.serialization.StringSerializer",
                "spring.kafka.producer.value-serializer=org.springframework.kafka.support.serializer.JsonSerializer",
                "API_KEY=test-key"
        })
@DisplayName("Outbox to Kafka end-to-end (Testcontainers, KRaft)")
class OutboxKafkaEndToEndIT {

    private static final String API_KEY_HEADER = "X-API-Key";
    private static final String REQUEST_ID_HEADER = "X-Request-ID";
    private static final String TOPIC = "dataops-raw-ingest";
    private static final String CORRELATION_ID = "e2e-trace-1";
    private static final long AWAIT_TIMEOUT_MS = 30_000;

    @Container
    @ServiceConnection
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:15-alpine")
            .withDatabaseName("dataops")
            .withUsername("test")
            .withPassword("test");

    @Container
    static final KafkaContainer KAFKA = new KafkaContainer(
            DockerImageName.parse("apache/kafka:3.8.0"));

    @LocalServerPort
    int port;

    @Autowired
    TestRestTemplate restTemplate;

    @Autowired
    OutboxRepository outboxRepository;

    @DynamicPropertySource
    static void kafkaProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.kafka.bootstrap-servers", KAFKA::getBootstrapServers);
    }

    @BeforeEach
    void useJdkHttpClient() {
        // HttpURLConnection throws HttpRetryException instead of returning a 401
        // response when a POST body hits an authentication failure.
        restTemplate.getRestTemplate().setRequestFactory(new JdkClientHttpRequestFactory());
    }

    private HttpHeaders authedHeaders() {
        HttpHeaders h = new HttpHeaders();
        h.setContentType(MediaType.APPLICATION_JSON);
        h.set(API_KEY_HEADER, "test-key");
        h.set(REQUEST_ID_HEADER, CORRELATION_ID);
        return h;
    }

    private static OutboxEvent awaitPublished(OutboxRepository repo, String aggregateId) {
        long deadline = System.currentTimeMillis() + AWAIT_TIMEOUT_MS;
        while (System.currentTimeMillis() < deadline) {
            var page = repo.findByStatusOrderByCreatedAtAsc(OutboxStatus.PUBLISHED,
                    PageRequest.of(0, 10));
            for (OutboxEvent event : page.getContent()) {
                if (aggregateId.equals(event.getAggregateId())) {
                    return event;
                }
            }
            sleepQuietly(300);
        }
        fail("Outbox event aggregateId=" + aggregateId + " did not reach PUBLISHED within "
                + AWAIT_TIMEOUT_MS + "ms");
        return null;
    }

    private static void sleepQuietly(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    @Test
    @DisplayName("Ingested JSON record is published to dataops-raw-ingest and outbox row reaches PUBLISHED")
    void ingestedRecordIsPublishedToKafka() throws Exception {
        Map<String, Object> payload = Map.of("value", 42, "label", "e2e");

        // 1) Ingest -> 201 Created.
        HttpEntity<Map<String, Object>> ingest = new HttpEntity<>(payload, authedHeaders());
        ResponseEntity<Map> ingestResponse = restTemplate.exchange(
                "http://localhost:" + port + "/api/v1/ingest/json",
                HttpMethod.POST, ingest, Map.class);
        assertEquals(201, ingestResponse.getStatusCode().value());
        assertNotNull(ingestResponse.getBody());
        String recordId = String.valueOf(ingestResponse.getBody().get("id"));
        assertNotNull(recordId, "Ingest response must include the record id");
        assertEquals(CORRELATION_ID, ingestResponse.getHeaders().getFirst(REQUEST_ID_HEADER),
                "the filter must echo X-Request-ID");
        assertEquals(CORRELATION_ID, ingestResponse.getBody().get("correlation_id"),
                "the persisted record must carry the request correlation id");

        // 2) Wait for the relay to publish and mark the outbox row PUBLISHED.
        OutboxEvent published = awaitPublished(outboxRepository, recordId);
        assertEquals(CORRELATION_ID, published.getCorrelationId(),
                "the outbox row must carry the correlation id for header propagation");

        // 3) Consume from the topic and assert the published record matches.
        Properties props = new Properties();
        props.put(ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG, KAFKA.getBootstrapServers());
        props.put(ConsumerConfig.GROUP_ID_CONFIG, "dataops-e2e-test");
        props.put(ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, "earliest");
        props.put(ConsumerConfig.ENABLE_AUTO_COMMIT_CONFIG, "false");
        props.put(ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class.getName());
        props.put(ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class.getName());

        ObjectMapper objectMapper = new ObjectMapper();
        long deadline = System.currentTimeMillis() + AWAIT_TIMEOUT_MS;
        boolean found = false;
        try (KafkaConsumer<String, String> consumer = new KafkaConsumer<>(props)) {
            consumer.subscribe(List.of(TOPIC));
            while (System.currentTimeMillis() < deadline && !found) {
                ConsumerRecords<String, String> records = consumer.poll(Duration.ofSeconds(1));
                for (ConsumerRecord<String, String> record : records) {
                    if (recordId.equals(record.key())) {
                        JsonNode node = objectMapper.readTree(record.value());
                        assertEquals("api", node.get("source").asText());
                        assertEquals("JSON", node.get("type").asText());
                        JsonNode data = node.get("data");
                        assertNotNull(data);
                        assertEquals(42, data.get("value").asInt());
                        assertEquals("e2e", data.get("label").asText());

                        Header header = record.headers().lastHeader(REQUEST_ID_HEADER);
                        assertNotNull(header, "Kafka record must carry the X-Request-ID header");
                        assertArrayEquals(CORRELATION_ID.getBytes(java.nio.charset.StandardCharsets.UTF_8),
                                header.value());
                        found = true;
                        break;
                    }
                }
            }
        }
        assertTrue(found, "Did not consume the expected record from topic " + TOPIC);
    }

    @Test
    @DisplayName("Query-parameter API key is rejected (header-only auth)")
    void queryParameterApiKeyIsRejected() {
        HttpHeaders noHeader = new HttpHeaders();
        noHeader.setContentType(MediaType.APPLICATION_JSON);
        HttpEntity<Map<String, Object>> ingest = new HttpEntity<>(Map.of("value", 1), noHeader);
        ResponseEntity<Map> response = restTemplate.exchange(
                "http://localhost:" + port + "/api/v1/ingest/json?apiKey=test-key",
                HttpMethod.POST, ingest, Map.class);
        assertEquals(401, response.getStatusCode().value(),
                "API key supplied via query parameter must not be accepted");
    }
}
