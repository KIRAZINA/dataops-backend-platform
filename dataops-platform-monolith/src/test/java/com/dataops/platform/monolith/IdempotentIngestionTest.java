package com.dataops.platform.monolith;

import com.dataops.platform.streaming.outbox.OutboxRelayService;
import com.dataops.platform.streaming.outbox.OutboxRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * End-to-end idempotency + lineage behaviour through the real HTTP stack.
 *
 * <p>Covers:
 * <ul>
 *   <li>first {@code POST /api/v1/ingest/json} with {@code Idempotency-Key}
 *       returns {@code 201} and persists correlation id + content hash;</li>
 *   <li>a replay with the same {@code (X-Source, Idempotency-Key)} returns
 *       {@code 200}, the {@code X-Idempotent-Replay} header, and the same
 *       record id without writing a second row or outbox event;</li>
 *   <li>the same key under a different source creates a distinct record;</li>
 *   <li>a CSV upload stamps one shared {@code batch_id} on every row;</li>
 *   <li>requests without a key are never deduplicated.</li>
 * </ul>
 *
 * <p>The scheduled relay is replaced with a mock so outbox rows stay
 * {@code PENDING} while the assertions run.
 */
@SpringBootTest(
        classes = DataOpsMonolithApplication.class,
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
                "spring.datasource.url=jdbc:h2:mem:idempotent-ingestion;DB_CLOSE_DELAY=-1",
                "spring.datasource.driver-class-name=org.h2.Driver",
                "spring.datasource.username=sa",
                "spring.datasource.password=",
                "spring.jpa.hibernate.ddl-auto=create-drop",
                "spring.jpa.database-platform=org.hibernate.dialect.H2Dialect",
                "spring.jpa.properties.hibernate.dialect=org.hibernate.dialect.H2Dialect",
                "spring.jpa.properties.hibernate.format_sql=false",
                "spring.flyway.enabled=false",
                "app.kafka.enabled=true",
                "spring.kafka.bootstrap-servers=localhost:19092",
                "API_KEY=test-key"
        })
@DisplayName("Idempotent ingestion + lineage end-to-end")
class IdempotentIngestionTest {

    private static final String API_KEY = "test-key";

    @LocalServerPort
    int port;

    @Autowired
    TestRestTemplate restTemplate;

    @Autowired
    JdbcTemplate jdbcTemplate;

    @Autowired
    OutboxRepository outboxRepository;

    @MockBean
    OutboxRelayService outboxRelayService;

    @BeforeEach
    void resetState() {
        outboxRepository.deleteAll();
        jdbcTemplate.update("DELETE FROM persisted_record");
    }

    private String url(String path) {
        return "http://localhost:" + port + path;
    }

    private HttpHeaders jsonHeaders(String source, String idempotencyKey, String requestId) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.set("X-API-Key", API_KEY);
        if (source != null) {
            headers.set("X-Source", source);
        }
        if (idempotencyKey != null) {
            headers.set("Idempotency-Key", idempotencyKey);
        }
        if (requestId != null) {
            headers.set("X-Request-ID", requestId);
        }
        return headers;
    }

    private ResponseEntity<Map> postJson(Map<String, Object> payload, HttpHeaders headers) {
        return restTemplate.exchange(url("/api/v1/ingest/json"), HttpMethod.POST,
                new HttpEntity<>(payload, headers), Map.class);
    }

    private long countBySourceAndKey(String source, String key) {
        Long count = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM persisted_record WHERE source = ? AND idempotency_key = ?",
                Long.class, source, key);
        return count == null ? 0L : count;
    }

    @Test
    @DisplayName("Replaying an Idempotency-Key returns 200, the same id, and writes nothing new")
    void replayReturnsExistingRecord() {
        Map<String, Object> payload = Map.of("value", 42, "label", "idem");

        ResponseEntity<Map> first = postJson(payload,
                jsonHeaders("idem-src", "key-123", "trace-abc"));
        assertEquals(201, first.getStatusCode().value());
        assertNotNull(first.getBody());
        String firstId = String.valueOf(first.getBody().get("id"));

        assertEquals("trace-abc", first.getHeaders().getFirst("X-Request-ID"),
                "the filter must echo the request correlation id");
        assertEquals("trace-abc", first.getBody().get("correlation_id"));
        assertEquals("key-123", first.getBody().get("idempotency_key"));
        String contentHash = (String) first.getBody().get("content_hash");
        assertNotNull(contentHash, "content_hash must be populated on ingest");
        assertEquals(64, contentHash.length());
        assertEquals(1L, countBySourceAndKey("idem-src", "key-123"));
        assertEquals(1L, outboxRepository.count());

        ResponseEntity<Map> replay = postJson(payload,
                jsonHeaders("idem-src", "key-123", "trace-abc"));
        assertEquals(200, replay.getStatusCode().value(),
                "a replayed idempotency key must return 200, not 201");
        assertEquals("true", replay.getHeaders().getFirst("X-Idempotent-Replay"));
        assertNotNull(replay.getBody());
        assertEquals(firstId, String.valueOf(replay.getBody().get("id")),
                "the existing record must be returned unchanged");

        assertEquals(1L, countBySourceAndKey("idem-src", "key-123"),
                "a replay must not insert a second row");
        assertEquals(1L, outboxRepository.count(),
                "a replay must not emit a second outbox event");
    }

    @Test
    @DisplayName("The same Idempotency-Key under a different source creates a distinct record")
    void sameKeyDifferentSourceIsDistinct() {
        Map<String, Object> payload = Map.of("value", 7);

        ResponseEntity<Map> first = postJson(payload, jsonHeaders("source-a", "shared-key", null));
        assertEquals(201, first.getStatusCode().value());
        String firstId = String.valueOf(first.getBody().get("id"));

        ResponseEntity<Map> second = postJson(payload, jsonHeaders("source-b", "shared-key", null));
        assertEquals(201, second.getStatusCode().value());
        String secondId = String.valueOf(second.getBody().get("id"));

        assertNotEquals(firstId, secondId, "idempotency keys are scoped per source");
        assertEquals(1L, countBySourceAndKey("source-a", "shared-key"));
        assertEquals(1L, countBySourceAndKey("source-b", "shared-key"));
    }

    @Test
    @DisplayName("Requests without an Idempotency-Key are never deduplicated")
    void requestsWithoutKeyAreNotDeduplicated() {
        Map<String, Object> payload = Map.of("value", 1);

        assertEquals(201, postJson(payload, jsonHeaders("no-key-src", null, null))
                .getStatusCode().value());
        assertEquals(201, postJson(payload, jsonHeaders("no-key-src", null, null))
                .getStatusCode().value());

        Long rows = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM persisted_record WHERE source = 'no-key-src'", Long.class);
        assertEquals(2L, rows, "NULL idempotency keys must not collide in the unique index");
    }

    @Test
    @DisplayName("A generated X-Request-ID is echoed and persisted when the header is absent")
    void generatedCorrelationIdIsEchoed() {
        ResponseEntity<Map> response = postJson(Map.of("value", 5),
                jsonHeaders("generated-src", null, null));

        assertEquals(201, response.getStatusCode().value());
        String echoed = response.getHeaders().getFirst("X-Request-ID");
        assertNotNull(echoed, "the filter must generate and echo a correlation id");
        assertNotNull(response.getBody());
        assertEquals(echoed, response.getBody().get("correlation_id"),
                "the persisted correlation id must match the echoed header");
    }

    @Test
    @DisplayName("CSV upload shares one batch_id and correlation id across every row")
    void csvUploadSharesBatchId() {
        HttpHeaders headers = jsonHeaders("csv-src", null, "csv-trace-1");
        headers.setContentType(MediaType.parseMediaType("text/csv"));
        String csv = "id,name\n1,alpha\n2,beta";

        ResponseEntity<List> response = restTemplate.exchange(
                url("/api/v1/ingest/csv"), HttpMethod.POST,
                new HttpEntity<>(csv, headers), List.class);

        assertEquals(201, response.getStatusCode().value());
        assertNotNull(response.getBody());
        List<?> body = response.getBody();
        assertEquals(2, body.size());

        Map<?, ?> first = (Map<?, ?>) body.get(0);
        Map<?, ?> second = (Map<?, ?>) body.get(1);
        Object batchId = first.get("batch_id");
        assertNotNull(batchId, "every CSV row must carry the shared batch_id");
        assertEquals(batchId, second.get("batch_id"));
        assertEquals("csv-trace-1", first.get("correlation_id"));

        Long distinctBatches = jdbcTemplate.queryForObject(
                "SELECT COUNT(DISTINCT batch_id) FROM persisted_record WHERE source = 'csv-src'",
                Long.class);
        assertEquals(1L, distinctBatches, "all CSV rows must share exactly one batch_id");

        Long distinctCorrelations = jdbcTemplate.queryForObject(
                "SELECT COUNT(DISTINCT correlation_id) FROM persisted_record WHERE source = 'csv-src'",
                Long.class);
        assertEquals(1L, distinctCorrelations);
        assertTrue(outboxRepository.count() >= 2L, "each batch record emits an outbox event");
    }
}
