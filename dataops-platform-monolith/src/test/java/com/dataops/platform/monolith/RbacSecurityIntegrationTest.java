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

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * End-to-end RBAC tests against the real filter chain.
 *
 * <p>Verifies the three API keys map to their roles and that the path rules
 * from {@link com.dataops.platform.monolith.config.SecurityConfig} are enforced:
 * <ul>
 *   <li>{@code PLATFORM_ADMIN} (API_KEY) can do everything;</li>
 *   <li>{@code INGEST_WRITER} (WRITER_API_KEY) can ingest but not read records,
 *       inspect quarantine, or delete records;</li>
 *   <li>{@code DATA_READER} (READER_API_KEY) can read records/schemas but not
 *       ingest or operate the outbox.</li>
 * </ul>
 * Role violations must be {@code 403 Forbidden} with the platform JSON envelope,
 * not {@code 401}.
 */
@SpringBootTest(
        classes = DataOpsMonolithApplication.class,
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
                "spring.datasource.url=jdbc:h2:mem:rbac-test;DB_CLOSE_DELAY=-1",
                "spring.datasource.driver-class-name=org.h2.Driver",
                "spring.datasource.username=sa",
                "spring.datasource.password=",
                "spring.jpa.hibernate.ddl-auto=create-drop",
                "spring.jpa.database-platform=org.hibernate.dialect.H2Dialect",
                "spring.jpa.properties.hibernate.dialect=org.hibernate.dialect.H2Dialect",
                "spring.jpa.properties.hibernate.format_sql=false",
                "spring.flyway.enabled=false",
                "app.kafka.enabled=false",
                "app.security.api-key=admin-key",
                "app.security.writer-api-key=writer-key",
                "app.security.reader-api-key=reader-key",
                "API_KEY=admin-key"
        })
@DisplayName("RBAC: writer / reader / platform-admin API keys")
class RbacSecurityIntegrationTest {

    private static final String ADMIN_KEY = "admin-key";
    private static final String WRITER_KEY = "writer-key";
    private static final String READER_KEY = "reader-key";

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

    private HttpHeaders headers(String apiKey) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.set("X-API-Key", apiKey);
        return headers;
    }

    /**
     * List endpoints return JSON arrays, so read the body as a String and only
     * assert on the status unless a specific field is needed.
     */
    private ResponseEntity<String> get(String path, String apiKey) {
        return restTemplate.exchange(url(path), HttpMethod.GET,
                new HttpEntity<>(headers(apiKey)), String.class);
    }

    private ResponseEntity<Map> postJson(String source, String apiKey, Map<String, Object> payload) {
        HttpHeaders headers = headers(apiKey);
        headers.set("X-Source", source);
        return restTemplate.exchange(url("/api/v1/ingest/json"), HttpMethod.POST,
                new HttpEntity<>(payload, headers), Map.class);
    }

    private ResponseEntity<String> delete(String path, String apiKey) {
        return restTemplate.exchange(url(path), HttpMethod.DELETE,
                new HttpEntity<>(headers(apiKey)), String.class);
    }

    private static void assertForbidden(ResponseEntity<?> response, String scenario) {
        assertEquals(403, response.getStatusCode().value(),
                scenario + " must be 403 Forbidden, not 401 or 2xx");
        Object body = response.getBody();
        assertNotNull(body, scenario + " must return a JSON error body");
        if (body instanceof Map<?, ?> map) {
            assertEquals(403, map.get("status"));
            assertEquals("Forbidden", map.get("error"));
            return;
        }
        String json = body.toString();
        assertTrue(json.contains("\"status\":403"),
                scenario + " must return the JSON envelope, got: " + json);
        assertTrue(json.contains("\"error\":\"Forbidden\""),
                scenario + " must return the JSON envelope, got: " + json);
    }

    @Test
    @DisplayName("INGEST_WRITER can ingest but cannot read records, quarantine, or delete")
    void writerRoleIsIngestOnly() {
        assertEquals(201, postJson("rbac-writer", WRITER_KEY, Map.of("value", 1))
                .getStatusCode().value());

        assertForbidden(get("/api/v1/records", WRITER_KEY), "writer GET /records");
        assertForbidden(get("/api/v1/quarantine", WRITER_KEY), "writer GET /quarantine");
        assertForbidden(delete("/api/v1/records/1", WRITER_KEY), "writer DELETE /records/{id}");
    }

    @Test
    @DisplayName("DATA_READER can read records and schemas but cannot ingest or operate the outbox")
    void readerRoleIsReadOnly() {
        assertEquals(200, get("/api/v1/records", READER_KEY).getStatusCode().value());
        assertEquals(200, get("/api/v1/schemas", READER_KEY).getStatusCode().value());

        assertForbidden(postJson("rbac-reader", READER_KEY, Map.of("value", 2)),
                "reader POST /ingest/json");
        assertForbidden(restTemplate.exchange(url("/api/v1/outbox/failed/retry"), HttpMethod.POST,
                new HttpEntity<>(headers(READER_KEY)), Map.class),
                "reader POST /outbox/failed/retry");
    }

    @Test
    @DisplayName("PLATFORM_ADMIN can access every endpoint")
    void adminRoleHasFullAccess() {
        ResponseEntity<Map> ingested = postJson("rbac-admin", ADMIN_KEY, Map.of("value", 3));
        assertEquals(201, ingested.getStatusCode().value());
        assertNotNull(ingested.getBody());
        String recordId = String.valueOf(ingested.getBody().get("id"));

        assertEquals(200, get("/api/v1/records", ADMIN_KEY).getStatusCode().value());
        assertEquals(200, get("/api/v1/quarantine", ADMIN_KEY).getStatusCode().value());
        assertEquals(200, get("/api/v1/schemas", ADMIN_KEY).getStatusCode().value());
        assertEquals(200, get("/api/v1/outbox/stats", ADMIN_KEY).getStatusCode().value());

        assertEquals(204, delete("/api/v1/records/" + recordId, ADMIN_KEY)
                .getStatusCode().value());
        assertEquals(404, get("/api/v1/records/" + recordId, ADMIN_KEY)
                .getStatusCode().value());
    }

    @Test
    @DisplayName("Missing or unknown API keys are still rejected with 401")
    void unknownKeyIsUnauthorized() {
        HttpHeaders noKey = new HttpHeaders();
        noKey.setContentType(MediaType.APPLICATION_JSON);

        assertEquals(401, restTemplate.exchange(url("/api/v1/records"), HttpMethod.GET,
                new HttpEntity<>(noKey), Map.class).getStatusCode().value());
        assertEquals(401, get("/api/v1/records", "definitely-not-a-configured-key")
                .getStatusCode().value());
        assertEquals(401, get("/api/v1/records", "change-me").getStatusCode().value());
    }
}
