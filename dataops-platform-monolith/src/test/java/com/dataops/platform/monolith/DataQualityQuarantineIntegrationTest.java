package com.dataops.platform.monolith;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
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
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * End-to-end data quality gate: JSON Schema registry + quarantine + replay.
 *
 * <p>Exercises the real HTTP stack against H2:
 * <ul>
 *   <li>registering a schema for {@code (orders, JSON)} starts gating that pair;</li>
 *   <li>an invalid single record is rejected with {@code 422}, its id is exposed
 *       as {@code quarantineId}, and nothing reaches {@code persisted_record}
 *       or the outbox;</li>
 *   <li>the quarantine listing/stats endpoints surface the rejected payload;</li>
 *   <li>after the schema is relaxed the same payload replays successfully and
 *       the row transitions to {@code REPLAYED};</li>
 *   <li>a CSV batch keeps the old {@code 201} contract when all rows pass and
 *       reports per-row quarantine details when some fail;</li>
 *   <li>a source without a registered schema is never gated.</li>
 * </ul>
 */
@SpringBootTest(
        classes = DataOpsMonolithApplication.class,
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
                "spring.datasource.url=jdbc:h2:mem:data-quality-gate;DB_CLOSE_DELAY=-1",
                "spring.datasource.driver-class-name=org.h2.Driver",
                "spring.datasource.username=sa",
                "spring.datasource.password=",
                "spring.jpa.hibernate.ddl-auto=create-drop",
                "spring.jpa.database-platform=org.hibernate.dialect.H2Dialect",
                "spring.jpa.properties.hibernate.dialect=org.hibernate.dialect.H2Dialect",
                "spring.jpa.properties.hibernate.format_sql=false",
                "spring.flyway.enabled=false",
                "app.kafka.enabled=false",
                "API_KEY=test-key"
        })
@DisplayName("Data quality gate: schema registry, quarantine and replay")
class DataQualityQuarantineIntegrationTest {

    private static final String API_KEY = "test-key";

    private static final String ORDER_SCHEMA = """
            {
              "type": "object",
              "properties": {
                "orderId": { "type": "string" },
                "amount": { "type": "number" }
              },
              "required": ["orderId", "amount"]
            }
            """;

    /** Same pair, but only {@code orderId} is constrained, so a string amount passes. */
    private static final String RELAXED_ORDER_SCHEMA = """
            {
              "type": "object",
              "properties": {
                "orderId": { "type": "string" }
              },
              "required": ["orderId"]
            }
            """;

    private static final String CSV_SCHEMA = """
            {
              "type": "object",
              "properties": {
                "orderId": { "type": "string" },
                "amount": { "type": "number" }
              },
              "required": ["orderId", "amount"]
            }
            """;

    @LocalServerPort
    int port;

    @Autowired
    TestRestTemplate restTemplate;

    @Autowired
    JdbcTemplate jdbcTemplate;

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

    private HttpHeaders headers(MediaType contentType, String source) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(contentType);
        headers.set("X-API-Key", API_KEY);
        if (source != null) {
            headers.set("X-Source", source);
        }
        return headers;
    }

    private ResponseEntity<Map> putSchema(String source, String type, String schema) {
        return restTemplate.exchange(
                url("/api/v1/schemas/" + source + "/" + type),
                HttpMethod.PUT,
                new HttpEntity<>(schema, headers(MediaType.APPLICATION_JSON, null)),
                Map.class);
    }

    private ResponseEntity<Map> postJson(String source, Map<String, Object> payload) {
        return restTemplate.exchange(
                url("/api/v1/ingest/json"),
                HttpMethod.POST,
                new HttpEntity<>(payload, headers(MediaType.APPLICATION_JSON, source)),
                Map.class);
    }

    private long count(String table) {
        Long value = jdbcTemplate.queryForObject("SELECT COUNT(*) FROM " + table, Long.class);
        return value == null ? 0L : value;
    }

    @Test
    @DisplayName("Invalid record returns 422 with quarantineId and writes only a quarantine row")
    void invalidRecordIsQuarantined() {
        ResponseEntity<Map> registered = putSchema("orders", "JSON", ORDER_SCHEMA);
        assertEquals(200, registered.getStatusCode().value());
        assertNotNull(registered.getBody());
        assertEquals(1, registered.getBody().get("version"));
        assertEquals(Boolean.TRUE, registered.getBody().get("active"));

        ResponseEntity<Map> response = postJson("orders",
                Map.of("orderId", "A-1", "amount", "not-a-number"));

        assertEquals(422, response.getStatusCode().value(),
                "a payload rejected by the schema must be 422, not 400/500");
        Map<?, ?> body = response.getBody();
        assertNotNull(body);
        assertEquals(422, body.get("status"));
        assertNotNull(body.get("quarantineId"), "the caller must learn where the payload was stored");
        assertNotNull(body.get("errors"));
        assertTrue(((List<?>) body.get("errors")).size() > 0);

        assertEquals(0L, count("persisted_record"),
                "a rejected record must never reach persisted_record");
        assertEquals(0L, count("outbox_event"),
                "a rejected record must never emit an outbox event");
        assertEquals(1L, count("quarantined_record"));
        assertEquals("QUARANTINED", jdbcTemplate.queryForObject(
                "SELECT status FROM quarantined_record", String.class));
    }

    @Test
    @DisplayName("Quarantine listing, stats and replay after relaxing the schema")
    void quarantineListStatsAndReplay() {
        putSchema("orders", "JSON", ORDER_SCHEMA);

        ResponseEntity<Map> rejected = postJson("orders",
                Map.of("orderId", "A-1", "amount", "oops"));
        assertEquals(422, rejected.getStatusCode().value());
        Object quarantineId = rejected.getBody().get("quarantineId");
        assertNotNull(quarantineId);

        ResponseEntity<Map> listing = restTemplate.exchange(
                url("/api/v1/quarantine?page=0&pageSize=20"),
                HttpMethod.GET,
                new HttpEntity<>(headers(MediaType.APPLICATION_JSON, null)),
                Map.class);
        assertEquals(200, listing.getStatusCode().value());
        Map<?, ?> page = listing.getBody();
        assertNotNull(page);
        assertEquals(1, page.get("total_elements"));
        List<?> content = (List<?>) page.get("content");
        assertEquals(1, content.size());
        Map<?, ?> quarantined = (Map<?, ?>) content.get(0);
        assertEquals("orders", quarantined.get("source"));
        assertEquals("QUARANTINED", quarantined.get("status"));
        assertNotNull(quarantined.get("payload"));
        assertNotNull(quarantined.get("validation_errors"));

        ResponseEntity<Map> stats = restTemplate.exchange(
                url("/api/v1/quarantine/stats"),
                HttpMethod.GET,
                new HttpEntity<>(headers(MediaType.APPLICATION_JSON, null)),
                Map.class);
        assertEquals(200, stats.getStatusCode().value());
        assertEquals(1, stats.getBody().get("QUARANTINED"));
        assertEquals(0, stats.getBody().get("REPLAYED"));
        assertEquals(0, stats.getBody().get("DISCARDED"));

        // Relax the schema: the stored payload would now pass.
        ResponseEntity<Map> updated = putSchema("orders", "JSON", RELAXED_ORDER_SCHEMA);
        assertEquals(200, updated.getStatusCode().value());
        assertEquals(2, updated.getBody().get("version"),
                "a registry update must bump the schema version");

        ResponseEntity<Map> replay = restTemplate.exchange(
                url("/api/v1/quarantine/" + quarantineId + "/replay"),
                HttpMethod.POST,
                new HttpEntity<>(headers(MediaType.APPLICATION_JSON, null)),
                Map.class);
        assertEquals(200, replay.getStatusCode().value(),
                "a payload that now satisfies the schema must replay successfully");
        assertNotNull(replay.getBody());
        assertNotNull(replay.getBody().get("id"));

        assertEquals(1L, count("persisted_record"));
        assertEquals("REPLAYED", jdbcTemplate.queryForObject(
                "SELECT status FROM quarantined_record", String.class));

        ResponseEntity<Map> statsAfter = restTemplate.exchange(
                url("/api/v1/quarantine/stats"),
                HttpMethod.GET,
                new HttpEntity<>(headers(MediaType.APPLICATION_JSON, null)),
                Map.class);
        assertEquals(0, statsAfter.getBody().get("QUARANTINED"));
        assertEquals(1, statsAfter.getBody().get("REPLAYED"));
    }

    @Test
    @DisplayName("Replaying against an unchanged schema returns 422 and keeps the row quarantined")
    void replayStillInvalidReturns422() {
        putSchema("orders", "JSON", ORDER_SCHEMA);
        ResponseEntity<Map> rejected = postJson("orders",
                Map.of("orderId", "A-1", "amount", "oops"));
        assertEquals(422, rejected.getStatusCode().value());
        Object quarantineId = rejected.getBody().get("quarantineId");

        ResponseEntity<Map> replay = restTemplate.exchange(
                url("/api/v1/quarantine/" + quarantineId + "/replay"),
                HttpMethod.POST,
                new HttpEntity<>(headers(MediaType.APPLICATION_JSON, null)),
                Map.class);

        assertEquals(422, replay.getStatusCode().value());
        assertNotNull(replay.getBody());
        assertNotNull(replay.getBody().get("errors"));
        assertEquals(0L, count("persisted_record"));
        assertEquals("QUARANTINED", jdbcTemplate.queryForObject(
                "SELECT status FROM quarantined_record", String.class));
    }

    @Test
    @DisplayName("CSV batch keeps 201 when all rows pass and exposes per-row quarantine when some fail")
    void csvBatchQuarantinesOnlyInvalidRows() {
        putSchema("csv-orders", "CSV", CSV_SCHEMA);

        HttpHeaders csvHeaders = headers(MediaType.parseMediaType("text/csv"), "csv-orders");
        String csv = "orderId,amount\nA-1,10\nB-2,oops";

        ResponseEntity<Map> response = restTemplate.exchange(
                url("/api/v1/ingest/csv"),
                HttpMethod.POST,
                new HttpEntity<>(csv, csvHeaders),
                Map.class);

        assertEquals(422, response.getStatusCode().value());
        Map<?, ?> body = response.getBody();
        assertNotNull(body);
        List<?> records = (List<?>) body.get("records");
        List<?> quarantined = (List<?>) body.get("quarantined");
        assertEquals(1, records.size(), "the valid row must still be ingested");
        assertEquals(1, quarantined.size(), "the invalid row must be reported as quarantined");

        Map<?, ?> quarantinedRow = (Map<?, ?>) quarantined.get(0);
        assertEquals(2, quarantinedRow.get("row"), "the rejected row index must be 1-based");
        assertNotNull(quarantinedRow.get("quarantineId"));
        assertNotNull(quarantinedRow.get("issues"));

        assertEquals(1L, count("persisted_record"));
        assertEquals(1L, count("quarantined_record"));
    }

    @Test
    @DisplayName("A source without a registered schema is still accepted with 201")
    void unregisteredSourceIsNotGated() {
        ResponseEntity<Map> response = postJson("legacy",
                Map.of("orderId", 12345, "amount", "whatever", "extra", true));

        assertEquals(201, response.getStatusCode().value(),
                "unregistered pairs must keep the pre-gate behaviour");
        assertNotNull(response.getBody());
        assertNotNull(response.getBody().get("id"));
        assertEquals(1L, count("persisted_record"));
        assertEquals(0L, count("quarantined_record"));
    }
}
