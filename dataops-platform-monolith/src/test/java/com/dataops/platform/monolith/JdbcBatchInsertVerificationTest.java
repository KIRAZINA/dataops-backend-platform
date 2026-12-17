package com.dataops.platform.monolith;

import com.dataops.platform.persistence.entity.PersistedRecord;
import com.dataops.platform.persistence.service.PersistenceService;
import org.hibernate.SessionFactory;
import org.hibernate.stat.Statistics;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;

import jakarta.persistence.EntityManagerFactory;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Verifies that the V5 SEQUENCE-based ID strategy lets Hibernate 6 issue real
 * JDBC batched INSERTs for {@link PersistenceService#saveBatchViaJpa}.
 */
@SpringBootTest(
        classes = DataOpsMonolithApplication.class,
        webEnvironment = SpringBootTest.WebEnvironment.MOCK,
        properties = {
                "spring.datasource.url=jdbc:h2:mem:jdbc-batch-sequence;DB_CLOSE_DELAY=-1;DB_CLOSE_ON_EXIT=FALSE",
                "spring.datasource.driver-class-name=org.h2.Driver",
                "spring.datasource.username=sa",
                "spring.datasource.password=",
                "spring.jpa.hibernate.ddl-auto=validate",
                "spring.jpa.database-platform=org.hibernate.dialect.H2Dialect",
                "spring.jpa.properties.hibernate.dialect=org.hibernate.dialect.H2Dialect",
                "spring.jpa.properties.hibernate.format_sql=false",
                "spring.jpa.properties.hibernate.jdbc.batch_size=50",
                "spring.jpa.properties.hibernate.order_inserts=true",
                "spring.jpa.properties.hibernate.generate_statistics=true",
                "spring.flyway.enabled=true",
                "spring.flyway.validate-on-migrate=true",
                "app.kafka.enabled=false",
                "API_KEY=test-key"
        })
@DisplayName("Hibernate JDBC batch inserts with SEQUENCE IDs")
class JdbcBatchInsertVerificationTest {

    private static final int RECORD_COUNT = 25;

    @Autowired
    private PersistenceService persistenceService;

    @Autowired
    private EntityManagerFactory entityManagerFactory;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Test
    @DisplayName("saveBatchViaJpa inserts 25 rows with one batched INSERT statement and sequence IDs")
    void saveBatchViaJpaUsesJdbcBatching() {
        Statistics statistics = entityManagerFactory.unwrap(SessionFactory.class).getStatistics();
        assertTrue(statistics.isStatisticsEnabled(),
                "hibernate.generate_statistics must be enabled for this verification");

        List<Map<String, Object>> payloads = IntStream.range(0, RECORD_COUNT)
                .mapToObj(i -> Map.<String, Object>of("index", i, "value", "row-" + i))
                .toList();

        jdbcTemplate.update("DELETE FROM persisted_record");
        statistics.clear();

        List<PersistedRecord> saved = persistenceService.saveBatchViaJpa(
                "jdbc-batch", "JSON", payloads, "batch-25", "correlation-25");

        assertEquals(RECORD_COUNT, saved.size());
        Set<Long> ids = new HashSet<>();
        for (PersistedRecord record : saved) {
            assertNotNull(record.getId(), "every record must receive a generated id");
            assertTrue(record.getId() > 0, "generated ids must be positive");
            ids.add(record.getId());
        }
        assertEquals(RECORD_COUNT, ids.size(), "generated ids must be unique");
        assertEquals(RECORD_COUNT, persistenceService.countBySource("jdbc-batch"));

        assertEquals(RECORD_COUNT, statistics.getEntityInsertCount(),
                "Hibernate must insert all entities in the batch");
        long preparedStatements = statistics.getPrepareStatementCount();
        assertTrue(preparedStatements > 0 && preparedStatements <= 5,
                "Expected one batched INSERT plus a small number of sequence fetches, "
                        + "but Hibernate prepared " + preparedStatements + " statements for "
                        + RECORD_COUNT + " inserts");

        // With batching, the sequence is advanced in allocationSize (50) blocks,
        // not once per row, and every row is persisted.
        Long rowCount = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM persisted_record WHERE source = ?", Long.class, "jdbc-batch");
        assertEquals((long) RECORD_COUNT, rowCount);
    }
}
