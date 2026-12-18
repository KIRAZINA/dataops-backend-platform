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
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.Arrays;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Proves the application can boot with Flyway owning the schema and Hibernate
 * running in {@code validate} mode.
 *
 * <p>Before Iteration 3 the monolith used {@code ddl-auto: update}, so schema
 * drift was silently "fixed" by Hibernate. This test runs the real Flyway
 * migrations {@code V1} (records), {@code V2} (outbox), {@code V3} (lineage),
 * {@code V4} (schema registry + quarantine), {@code V5} (sequences) and
 * {@code V6} (PostgreSQL JSONB/GIN, a no-op on H2) against H2 and fails if any
 * entity mapping no longer matches the migrated columns.
 */
@SpringBootTest(
        classes = DataOpsMonolithApplication.class,
        webEnvironment = SpringBootTest.WebEnvironment.MOCK,
        properties = {
                "spring.datasource.url=jdbc:h2:mem:flyway-schema-validate;DB_CLOSE_DELAY=-1;DB_CLOSE_ON_EXIT=FALSE",
                "spring.datasource.driver-class-name=org.h2.Driver",
                "spring.datasource.username=sa",
                "spring.datasource.password=",
                "spring.jpa.hibernate.ddl-auto=validate",
                "spring.jpa.database-platform=org.hibernate.dialect.H2Dialect",
                "spring.jpa.properties.hibernate.dialect=org.hibernate.dialect.H2Dialect",
                "spring.jpa.properties.hibernate.format_sql=false",
                "spring.flyway.enabled=true",
                "spring.flyway.validate-on-migrate=true",
                "app.kafka.enabled=false",
                "API_KEY=test-key"
        })
@DisplayName("Flyway-managed schema + Hibernate validate on H2")
class FlywaySchemaValidationTest {

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private Environment environment;

    @Autowired
    private PersistenceService persistenceService;

    @Autowired
    private OutboxRepository outboxRepository;

    @Autowired
    private Flyway flyway;

    @Test
    @DisplayName("Context starts with ddl-auto=validate and all migrated tables present")
    void contextLoadsWithValidateMode() {
        assertEquals("validate", environment.getProperty("spring.jpa.hibernate.ddl-auto"),
                "the monolith must validate the schema, never update it");

        Integer tables = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM INFORMATION_SCHEMA.TABLES "
                        + "WHERE TABLE_NAME IN ('PERSISTED_RECORD', 'OUTBOX_EVENT', "
                        + "'DATA_SCHEMA', 'QUARANTINED_RECORD')",
                Integer.class);
        assertEquals(4, tables, "Flyway must have created all tables before JPA validation");
    }

    @Test
    @DisplayName("Flyway applied V1, V2, V3, V4, V5 and V6 successfully")
    void flywayAppliedAllMigrations() {
        MigrationInfo[] applied = flyway.info().applied();

        List<String> versions = Arrays.stream(applied)
                .map(info -> info.getVersion().getVersion())
                .toList();
        assertEquals(List.of("1", "2", "3", "4", "5", "6"), versions,
                "all migrations must be applied in order");
        assertTrue(Arrays.stream(applied).allMatch(info -> info.getState() == MigrationState.SUCCESS),
                "every Flyway migration must have succeeded");
    }

    @Test
    @DisplayName("V6 is a no-op on H2: persisted_record.payload stays a TEXT/character varying column")
    void v6KeepsH2PayloadAsText() {
        String dataType = jdbcTemplate.queryForObject(
                "SELECT DATA_TYPE FROM INFORMATION_SCHEMA.COLUMNS "
                        + "WHERE TABLE_NAME = 'PERSISTED_RECORD' AND COLUMN_NAME = 'PAYLOAD'",
                String.class);
        assertEquals("CHARACTER VARYING", dataType,
                "H2 must keep the original TEXT column (reported as CHARACTER VARYING)");
    }

    @Test
    @DisplayName("V3 lineage/idempotency columns exist on the migrated schema")
    void lineageColumnsExist() {
        Integer recordColumns = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM INFORMATION_SCHEMA.COLUMNS "
                        + "WHERE TABLE_NAME = 'PERSISTED_RECORD' AND COLUMN_NAME IN "
                        + "('CORRELATION_ID', 'BATCH_ID', 'IDEMPOTENCY_KEY', 'CONTENT_HASH')",
                Integer.class);
        assertEquals(4, recordColumns, "V3 must add all four lineage columns to persisted_record");

        Integer outboxColumns = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM INFORMATION_SCHEMA.COLUMNS "
                        + "WHERE TABLE_NAME = 'OUTBOX_EVENT' AND COLUMN_NAME = 'CORRELATION_ID'",
                Integer.class);
        assertEquals(1, outboxColumns, "V3 must add correlation_id to outbox_event");
    }

    @Test
    @DisplayName("Entities round-trip against the Flyway-created TEXT/VARCHAR schema")
    void entitiesRoundTripAgainstMigratedSchema() {
        PersistedRecord saved = persistenceService.saveViaJpa(
                "schema-validation", "JSON", Map.of("probe", true));
        assertNotNull(saved.getId());
        assertTrue(persistenceService.findById(saved.getId()).isPresent(),
                "PersistedRecord must read back through the validated schema");

        OutboxEvent event = outboxRepository.save(OutboxEvent.builder()
                .aggregateId(String.valueOf(saved.getId()))
                .eventType("SCHEMA_VALIDATION_PROBE")
                .payload("{\"probe\":true}")
                .status(OutboxStatus.PENDING)
                .retries(0)
                .build());
        assertNotNull(event.getId());
        assertNotNull(event.getCreatedAt(),
                "outbox created_at must be populated by @CreationTimestamp");
        assertEquals(1, outboxRepository.countByStatus(OutboxStatus.PENDING));
    }
}
