package com.dataops.platform.monolith;

import com.dataops.platform.persistence.entity.PersistedRecord;
import com.dataops.platform.persistence.service.PersistenceService;
import com.dataops.platform.streaming.outbox.OutboxEvent;
import com.dataops.platform.streaming.outbox.OutboxRepository;
import com.dataops.platform.streaming.outbox.OutboxStatus;
import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.MigrationInfo;
import org.flywaydb.core.api.MigrationState;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.jdbc.core.ConnectionCallback;
import org.springframework.jdbc.core.JdbcTemplate;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.util.Arrays;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Same validation as {@link FlywaySchemaValidationTest}, but against a real
 * PostgreSQL instance. This is the guard for the PostgreSQL side of the
 * payload mapping: V6 converts {@code persisted_record.payload} to {@code JSONB}
 * and creates a GIN index, while {@code outbox_event.payload} remains
 * {@code TEXT}, and Hibernate {@code validate} accepted the migrated schema.
 *
 * <p>Docker-gated like {@link MonolithIntegrationTest}: enable with
 * {@code -DrunDockerIT=true}.
 */
@Testcontainers
@EnabledIfSystemProperty(named = "runDockerIT", matches = "true")
@SpringBootTest(
        classes = DataOpsMonolithApplication.class,
        webEnvironment = SpringBootTest.WebEnvironment.MOCK,
        properties = {
                "spring.jpa.hibernate.ddl-auto=validate",
                "spring.jpa.properties.hibernate.format_sql=false",
                "spring.flyway.enabled=true",
                "spring.flyway.validate-on-migrate=true",
                "app.kafka.enabled=false",
                "API_KEY=test-key"
        })
@DisplayName("Flyway-managed schema + Hibernate validate on PostgreSQL")
class PostgresSchemaValidationTest {

    @Container
    @ServiceConnection
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:15-alpine")
            .withDatabaseName("dataops")
            .withUsername("test")
            .withPassword("test");

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private PersistenceService persistenceService;

    @Autowired
    private OutboxRepository outboxRepository;

    @Autowired
    private Flyway flyway;

    @Test
    @DisplayName("Flyway V1-V6 apply and Hibernate validates against PostgreSQL JSONB/TEXT columns")
    void flywayAndHibernateValidateOnPostgres() {
        MigrationInfo[] applied = flyway.info().applied();
        List<String> versions = Arrays.stream(applied)
                .map(info -> info.getVersion().getVersion())
                .toList();
        assertEquals(List.of("1", "2", "3", "4", "5", "6"), versions);
        assertTrue(Arrays.stream(applied).allMatch(info -> info.getState() == MigrationState.SUCCESS));

        assertEquals("jsonb", jdbcTemplate.queryForObject(
                "SELECT data_type FROM information_schema.columns "
                        + "WHERE table_name = 'persisted_record' AND column_name = 'payload'",
                String.class),
                "V6 must convert persisted_record.payload to JSONB on PostgreSQL");
        assertEquals("text", jdbcTemplate.queryForObject(
                "SELECT data_type FROM information_schema.columns "
                        + "WHERE table_name = 'outbox_event' AND column_name = 'payload'",
                String.class));

        String indexDef = jdbcTemplate.queryForObject(
                "SELECT indexdef FROM pg_indexes "
                        + "WHERE tablename = 'persisted_record' "
                        + "AND indexname = 'idx_record_payload_gin'",
                String.class);
        assertNotNull(indexDef, "V6 must create idx_record_payload_gin");
        assertTrue(indexDef.toLowerCase().contains("using gin"),
                "idx_record_payload_gin must be a GIN index, got: " + indexDef);
        assertTrue(indexDef.contains("payload"),
                "idx_record_payload_gin must index payload, got: " + indexDef);
    }

    @Test
    @DisplayName("PostgreSQL payload filtering uses top-level JSONB key/value match and paginates deterministically")
    void payloadFilteringWorksOnPostgres() {
        var pageable = org.springframework.data.domain.PageRequest.of(
                0, 1,
                org.springframework.data.domain.Sort.by("ingestedAt").descending()
                        .and(org.springframework.data.domain.Sort.by("id").descending()));
        PersistedRecord first = persistenceService.saveViaJpa(
                "pg-filter", "JSON", Map.of("status", "ERROR", "seq", 1));
        PersistedRecord second = persistenceService.saveViaJpa(
                "pg-filter", "JSON", Map.of("status", "ERROR", "seq", 2));
        persistenceService.saveViaJpa(
                "pg-filter", "JSON", Map.of("status", "OK", "seq", 3));

        var page = persistenceService.findRecords(
                "pg-filter", "JSON", null, null, "status", "ERROR", pageable);

        assertEquals(2, page.getTotalElements());
        assertEquals(1, page.getContent().size());
        assertEquals(second.getId(), page.getContent().get(0).getId(),
                "tiebreaker and descending sort must return the newest matching record first");
        assertNotNull(first.getId());
    }

    @Test
    @DisplayName("GIN index idx_record_payload_gin can serve the JSONB containment predicate")
    void ginIndexSupportsContainmentPredicate() {
        String plan = jdbcTemplate.execute((ConnectionCallback<String>) connection -> {
            try (var statement = connection.createStatement()) {
                statement.execute("SET enable_seqscan = off");
                try (var resultSet = statement.executeQuery(
                        "EXPLAIN SELECT * FROM persisted_record "
                                + "WHERE payload @> jsonb_build_object('status', 'ERROR')")) {
                    StringBuilder builder = new StringBuilder();
                    while (resultSet.next()) {
                        builder.append(resultSet.getString(1)).append('\n');
                    }
                    return builder.toString();
                } finally {
                    statement.execute("RESET enable_seqscan");
                }
            }
        });

        assertNotNull(plan);
        assertTrue(plan.toLowerCase().contains("idx_record_payload_gin"),
                "The JSONB containment predicate must be able to use the GIN index, plan was:\n"
                        + plan);
    }

    @Test
    @DisplayName("Entities round-trip against the validated PostgreSQL schema")
    void entitiesRoundTripAgainstMigratedSchema() {
        PersistedRecord saved = persistenceService.saveViaJpa(
                "schema-validation", "JSON", Map.of("probe", true));
        assertNotNull(saved.getId());
        assertTrue(persistenceService.findById(saved.getId()).isPresent());

        OutboxEvent event = outboxRepository.save(OutboxEvent.builder()
                .aggregateId(String.valueOf(saved.getId()))
                .eventType("SCHEMA_VALIDATION_PROBE")
                .payload("{\"probe\":true}")
                .status(OutboxStatus.PENDING)
                .retries(0)
                .build());
        assertNotNull(event.getId());
        assertNotNull(event.getCreatedAt());
        assertEquals(1, outboxRepository.countByStatus(OutboxStatus.PENDING));
    }
}
