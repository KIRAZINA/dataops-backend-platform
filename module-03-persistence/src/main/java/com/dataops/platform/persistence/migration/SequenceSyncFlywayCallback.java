package com.dataops.platform.persistence.migration;

import org.flywaydb.core.api.MigrationInfo;
import org.flywaydb.core.api.callback.Callback;
import org.flywaydb.core.api.callback.Context;
import org.flywaydb.core.api.callback.Event;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;

/**
 * Advances the sequences introduced by {@code V5__switch_identity_to_sequence}
 * past the IDs of any rows that already existed before the migration.
 *
 * <p>A single SQL statement cannot do this portably: H2 accepts a scalar
 * subquery in {@code ALTER SEQUENCE ... RESTART WITH}, while PostgreSQL only
 * accepts a literal there and needs {@code setval(...)} for a computed value.
 * Computing {@code MAX(id)} via JDBC and issuing the standard
 * {@code ALTER SEQUENCE ... RESTART WITH <literal>} keeps one migration file
 * working on both engines.
 *
 * <p>The target is {@code MAX(id) + 50} because Hibernate's pooled sequence
 * optimizer treats the fetched sequence value as the high end of a 50-ID block
 * (the next generated id starts at {@code target - 49}, i.e. {@code MAX(id) + 1}).
 */
@Component
public class SequenceSyncFlywayCallback implements Callback {

    private static final Logger log = LoggerFactory.getLogger(SequenceSyncFlywayCallback.class);

    private static final String MIGRATION_VERSION = "5";
    private static final long ALLOCATION_SIZE = 50;

    @Override
    public String getCallbackName() {
        return "sequence-sync-after-v5";
    }

    @Override
    public boolean supports(Event event, Context context) {
        if (event != Event.AFTER_EACH_MIGRATE) {
            return false;
        }
        MigrationInfo migrationInfo = context.getMigrationInfo();
        return migrationInfo != null
                && migrationInfo.getVersion() != null
                && MIGRATION_VERSION.equals(migrationInfo.getVersion().getVersion());
    }

    @Override
    public boolean canHandleInTransaction(Event event, Context context) {
        return true;
    }

    @Override
    public void handle(Event event, Context context) {
        Connection connection = context.getConnection();
        try {
            syncSequence(connection, "persisted_record", "persisted_record_seq");
            syncSequence(connection, "outbox_event", "outbox_event_seq");
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to synchronize ID sequences after V5 migration", e);
        }
    }

    private void syncSequence(Connection connection, String tableName, String sequenceName)
            throws SQLException {
        if (!tableExists(connection, tableName)) {
            return;
        }
        long maxId;
        try (Statement statement = connection.createStatement();
             ResultSet rs = statement.executeQuery("SELECT MAX(id) FROM " + tableName)) {
            maxId = rs.next() ? rs.getLong(1) : 0L;
        }
        if (maxId <= 0L) {
            return;
        }
        long restartWith = Math.addExact(maxId, ALLOCATION_SIZE);
        try (Statement statement = connection.createStatement()) {
            statement.execute("ALTER SEQUENCE " + sequenceName + " RESTART WITH " + restartWith);
        }
        log.info("Advanced {} to {} (MAX({}.id) = {})", sequenceName, restartWith, tableName, maxId);
    }

    private boolean tableExists(Connection connection, String tableName) throws SQLException {
        DatabaseMetaData metaData = connection.getMetaData();
        try (ResultSet tables = metaData.getTables(
                connection.getCatalog(), null, "%", new String[]{"TABLE"})) {
            while (tables.next()) {
                if (tableName.equalsIgnoreCase(tables.getString("TABLE_NAME"))) {
                    return true;
                }
            }
        }
        return false;
    }
}
