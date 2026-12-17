package com.dataops.platform.monolith;

import com.dataops.platform.persistence.migration.SequenceSyncFlywayCallback;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Verifies the upgrade path for databases that already contain rows when
 * {@code V5__switch_identity_to_sequence.sql} is applied: both sequences must
 * be advanced past the highest existing ID.
 */
@DisplayName("V5 sequence synchronization for existing rows")
class SequenceSyncFlywayCallbackTest {

    private static final String JDBC_URL =
            "jdbc:h2:mem:sequence-sync-callback;DB_CLOSE_DELAY=-1;DB_CLOSE_ON_EXIT=FALSE";

    @Test
    @DisplayName("V5 advances persisted_record_seq and outbox_event_seq past MAX(id)")
    void advancesSequencesPastExistingMaxIds() throws Exception {
        Flyway.configure()
                .dataSource(JDBC_URL, "sa", "")
                .locations("classpath:db/migration")
                .target("4")
                .load()
                .migrate();

        try (Connection connection = DriverManager.getConnection(JDBC_URL, "sa", "");
             Statement statement = connection.createStatement()) {
            statement.executeUpdate(
                    "INSERT INTO persisted_record "
                            + "(id, source, type, ingested_at, payload, created_at) "
                            + "VALUES (100, 'seed', 'JSON', CURRENT_TIMESTAMP, '{}', CURRENT_TIMESTAMP)");
            statement.executeUpdate(
                    "INSERT INTO persisted_record "
                            + "(id, source, type, ingested_at, payload, created_at) "
                            + "VALUES (250, 'seed', 'JSON', CURRENT_TIMESTAMP, '{}', CURRENT_TIMESTAMP)");
            statement.executeUpdate(
                    "INSERT INTO outbox_event "
                            + "(id, aggregate_id, event_type, payload, status, retries, created_at) "
                            + "VALUES (7, '100', 'SEED_EVENT', '{}', 'PENDING', 0, CURRENT_TIMESTAMP)");
        }

        Flyway.configure()
                .dataSource(JDBC_URL, "sa", "")
                .locations("classpath:db/migration")
                .callbacks(new SequenceSyncFlywayCallback())
                .load()
                .migrate();

        try (Connection connection = DriverManager.getConnection(JDBC_URL, "sa", "");
             Statement statement = connection.createStatement()) {
            try (ResultSet rs = statement.executeQuery(
                    "SELECT NEXT VALUE FOR persisted_record_seq")) {
                rs.next();
                assertEquals(300L, rs.getLong(1),
                        "persisted_record_seq must advance past MAX(id) = 250");
            }
            try (ResultSet rs = statement.executeQuery(
                    "SELECT NEXT VALUE FOR outbox_event_seq")) {
                rs.next();
                assertEquals(57L, rs.getLong(1),
                        "outbox_event_seq must advance past MAX(id) = 7");
            }
        }
    }
}
