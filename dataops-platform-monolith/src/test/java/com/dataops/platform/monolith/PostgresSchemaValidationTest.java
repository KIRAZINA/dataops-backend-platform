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
 * {@code @Lob}/{@code TEXT} mapping decision: PostgreSQL exposes {@code TEXT}
 * as JDBC {@code VARCHAR}, so the payload columns must be mapped as VARCHAR
 * (not CLOB) for Hibernate {@code validate} to accept them.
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
    @DisplayName("Flyway V1/V2/V3/V4/V5 apply and Hibernate validates against PostgreSQL TEXT columns")
    void flywayAndHibernateValidateOnPostgres() {
        MigrationInfo[] applied = flyway.info().applied();
        List<String> versions = Arrays.stream(applied)
                .map(info -> info.getVersion().getVersion())
                .toList();
        assertEquals(List.of("1", "2", "3", "4", "5"), versions);
        assertTrue(Arrays.stream(applied).allMatch(info -> info.getState() == MigrationState.SUCCESS));

        assertEquals("text", jdbcTemplate.queryForObject(
                "SELECT data_type FROM information_schema.columns "
                        + "WHERE table_name = 'persisted_record' AND column_name = 'payload'",
                String.class));
        assertEquals("text", jdbcTemplate.queryForObject(
                "SELECT data_type FROM information_schema.columns "
                        + "WHERE table_name = 'outbox_event' AND column_name = 'payload'",
                String.class));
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
