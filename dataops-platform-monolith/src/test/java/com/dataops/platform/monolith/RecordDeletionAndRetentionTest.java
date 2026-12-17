package com.dataops.platform.monolith;

import com.dataops.platform.persistence.service.RetentionCleanupService;
import com.dataops.platform.streaming.outbox.OutboxRelayService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.actuate.observability.AutoConfigureObservability;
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

import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Managed record deletion, retention cleanup, and Airlock metrics.
 *
 * <p>Runs with Kafka enabled (relay mocked so rows stay PENDING and can be
 * asserted) and a 7-day retention window, against the real HTTP stack and H2.
 */
@AutoConfigureObservability
@SpringBootTest(
        classes = DataOpsMonolithApplication.class,
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {                "spring.datasource.url=jdbc:h2:mem:deletion-retention;DB_CLOSE_DELAY=-1",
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
                "app.retention.days=7",
                // Keep the scheduled purge out of the test window; tests call
                // purgeExpiredRecords() directly.
                "app.retention.cron=0 0 0 1 1 *",
                "API_KEY=admin-key"
        })
@DisplayName("Record deletion, retention and Airlock metrics")
class RecordDeletionAndRetentionTest {

    private static final String ADMIN_KEY = "admin-key";

    @LocalServerPort
    int port;

    @Autowired
    TestRestTemplate restTemplate;

    @Autowired
    JdbcTemplate jdbcTemplate;

    @Autowired
    RetentionCleanupService retentionCleanupService;

    @MockBean
    OutboxRelayService outboxRelayService;

    @BeforeEach
    void resetState() {
        jdbcTemplate.update("DELETE FROM quarantined_record");
        jdbcTemplate.update("DELETE FROM data_schema");
        jdbcTemplate.update("DELETE FROM outbox_event");
        jdbcTemplate.update("DELETE FROM persisted_record");
    }

    private String url(String path) {
        return "http://localhost:" + port + path;
    }

    private HttpHeaders adminJsonHeaders() {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.set("X-API-Key", ADMIN_KEY);
        return headers;
    }

    private ResponseEntity<Map> postJson(String source, Map<String, Object> payload,
                                         String idempotencyKey) {
        HttpHeaders headers = adminJsonHeaders();
        headers.set("X-Source", source);
        if (idempotencyKey != null) {
            headers.set("Idempotency-Key", idempotencyKey);
        }
        return restTemplate.exchange(url("/api/v1/ingest/json"), HttpMethod.POST,
                new HttpEntity<>(payload, headers), Map.class);
    }

    private ResponseEntity<Map> get(String path) {
        return restTemplate.exchange(url(path), HttpMethod.GET,
                new HttpEntity<>(adminJsonHeaders()), Map.class);
    }

    private ResponseEntity<Map> delete(String path) {
        return restTemplate.exchange(url(path), HttpMethod.DELETE,
                new HttpEntity<>(adminJsonHeaders()), Map.class);
    }

    @Test
    @DisplayName("DELETE /records/{id} removes the row and emits a RECORD_DELETED outbox event")
    void deleteRemovesRecordAndEmitsOutboxEvent() {
        ResponseEntity<Map> ingested = postJson("delete-src", Map.of("value", 1), null);
        assertEquals(201, ingested.getStatusCode().value());
        assertNotNull(ingested.getBody());
        String id = String.valueOf(ingested.getBody().get("id"));

        assertEquals(1L, countOutbox("DATA_RECORD_INGESTED"));
        assertEquals(200, get("/api/v1/records/" + id).getStatusCode().value());

        assertEquals(204, delete("/api/v1/records/" + id).getStatusCode().value(),
                "delete must return 204 No Content");
        assertEquals(404, get("/api/v1/records/" + id).getStatusCode().value(),
                "the deleted record must disappear from the read path");
        assertEquals(0L, jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM persisted_record WHERE id = ?", Long.class, Long.parseLong(id)));

        assertEquals(1L, countOutbox("RECORD_DELETED"),
                "kafka-enabled deletion must stage exactly one RECORD_DELETED event");
        String payload = jdbcTemplate.queryForObject(
                "SELECT payload FROM outbox_event WHERE event_type = 'RECORD_DELETED'", String.class);
        assertNotNull(payload);
        assertTrue(payload.contains("\"source\":\"delete-src\""), "unexpected payload: " + payload);
        assertEquals("PENDING", jdbcTemplate.queryForObject(
                "SELECT status FROM outbox_event WHERE event_type = 'RECORD_DELETED'", String.class));
    }

    @Test
    @DisplayName("Deleting an unknown or non-numeric id returns 404")
    void deleteUnknownOrInvalidIdReturns404() {
        assertEquals(404, delete("/api/v1/records/424242").getStatusCode().value());
        assertEquals(404, delete("/api/v1/records/not-a-number").getStatusCode().value());
        assertEquals(0L, countOutbox("RECORD_DELETED"));
    }

    @Test
    @DisplayName("Retention purge deletes only records older than retentionDays")
    void retentionDeletesOnlyExpiredRecords() {
        LocalDateTime now = LocalDateTime.now(ZoneOffset.UTC);
        insertRecord("retention-old", now.minusDays(30), "{\"age\":\"old\"}");
        insertRecord("retention-new", now.minusHours(1), "{\"age\":\"new\"}");
        insertRecord("retention-edge", now.minusDays(7).plusMinutes(5), "{\"age\":\"edge\"}");

        int deleted = retentionCleanupService.purgeExpiredRecords();

        assertEquals(1, deleted, "only the 30-day-old row is outside a 7-day window");
        assertEquals(0L, countBySource("retention-old"), "expired record must be purged");
        assertEquals(1L, countBySource("retention-new"), "recent record must be kept");
        assertEquals(1L, countBySource("retention-edge"),
                "a record inside the retention window must be kept even at the boundary");

        // Disabling retention (days <= 0) must be a no-op, never a wipe.
        int whenDisabled = newRetentionServiceWithDays(0).purgeExpiredRecords();
        assertEquals(0, whenDisabled);
        assertEquals(2L, jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM persisted_record", Long.class));
    }

    @Test
    @DisplayName("/actuator/prometheus exposes Airlock ingest, dedup, quarantine and outbox metrics")
    void prometheusExposesAirlockMetrics() {
        // ingested
        assertEquals(201, postJson("metrics-src", Map.of("value", 1), "metric-key-1")
                .getStatusCode().value());
        // deduplicated (same source + key)
        assertEquals(200, postJson("metrics-src", Map.of("value", 1), "metric-key-1")
                .getStatusCode().value());

        // quarantined: register a schema that the next payload violates
        HttpHeaders schemaHeaders = adminJsonHeaders();
        ResponseEntity<Map> registered = restTemplate.exchange(
                url("/api/v1/schemas/metrics-orders/JSON"), HttpMethod.PUT,
                new HttpEntity<>("""
                        {"type":"object","properties":{"amount":{"type":"number"}},
                         "required":["amount"]}
                        """, schemaHeaders),
                Map.class);
        assertEquals(200, registered.getStatusCode().value());
        assertEquals(422, postJson("metrics-orders", Map.of("amount", "not-a-number"), null)
                .getStatusCode().value());

        ResponseEntity<String> scrape = restTemplate.getForEntity(
                url("/actuator/prometheus"), String.class);
        assertEquals(200, scrape.getStatusCode().value(),
                "the Prometheus endpoint must be public and enabled");
        String body = scrape.getBody();
        assertNotNull(body);

        assertTrue(body.contains("dataops_records_ingested_total"),
                "missing dataops_records_ingested_total in:\n" + body);
        assertTrue(body.contains("dataops_records_deduplicated_total"),
                "missing dataops_records_deduplicated_total in:\n" + body);
        assertTrue(body.contains("dataops_records_quarantined_total"),
                "missing dataops_records_quarantined_total in:\n" + body);
        assertTrue(body.contains("dataops_outbox_pending"),
                "missing dataops_outbox_pending in:\n" + body);
    }

    private void insertRecord(String source, LocalDateTime ingestedAt, String payload) {
        Long id = jdbcTemplate.queryForObject(
                "SELECT COALESCE(MAX(id), 0) + 1 FROM persisted_record", Long.class);
        jdbcTemplate.update(
                "INSERT INTO persisted_record (id, source, type, ingested_at, payload, created_at) "
                        + "VALUES (?, ?, ?, ?, ?, ?)",
                id, source, "JSON", ingestedAt, payload, ingestedAt);
    }

    private long countBySource(String source) {
        Long count = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM persisted_record WHERE source = ?", Long.class, source);
        return count == null ? 0L : count;
    }

    private long countOutbox(String eventType) {
        Long count = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM outbox_event WHERE event_type = ?", Long.class, eventType);
        return count == null ? 0L : count;
    }

    private RetentionCleanupService newRetentionServiceWithDays(int days) {
        RetentionCleanupService service = new RetentionCleanupService(
                org.mockito.Mockito.mock(
                        com.dataops.platform.persistence.repository.jpa.JpaRecordRepository.class));
        org.springframework.test.util.ReflectionTestUtils.setField(service, "retentionDays", days);
        return service;
    }
}
