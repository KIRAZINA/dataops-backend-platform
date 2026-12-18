package db.migration;

import org.flywaydb.core.api.migration.BaseJavaMigration;
import org.flywaydb.core.api.migration.Context;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.sql.Connection;
import java.sql.Statement;
import java.util.Locale;

/**
 * V6: on PostgreSQL convert {@code persisted_record.payload} from {@code TEXT}
 * to {@code JSONB} and add a GIN index so top-level key/value containment
 * filters ({@code payload @> jsonb_build_object(...)}) can use the index.
 *
 * <p>H2 tests and local development keep the original {@code TEXT} column, so
 * on every non-PostgreSQL database this migration is an intentional no-op.
 * The migration is implemented in Java rather than vendor-specific SQL folders
 * so it is discovered through the existing {@code classpath:db/migration}
 * location with no Spring Flyway configuration changes.
 */
public class V6__AddJsonbPayloadAndGinIndex extends BaseJavaMigration {

    private static final Logger log = LoggerFactory.getLogger(V6__AddJsonbPayloadAndGinIndex.class);

    @Override
    public void migrate(Context context) throws Exception {
        Connection connection = context.getConnection();
        String productName = connection.getMetaData().getDatabaseProductName();
        boolean postgres = productName != null
                && productName.toLowerCase(Locale.ROOT).contains("postgresql");

        if (!postgres) {
            log.info("Flyway V6: {} detected; keeping persisted_record.payload as TEXT (no-op)",
                    productName);
            return;
        }

        try (Statement statement = connection.createStatement()) {
            statement.execute("ALTER TABLE persisted_record "
                    + "ALTER COLUMN payload TYPE JSONB USING payload::jsonb");
            statement.execute("CREATE INDEX IF NOT EXISTS idx_record_payload_gin "
                    + "ON persisted_record USING GIN (payload)");
        }
        log.info("Flyway V6: converted persisted_record.payload to JSONB and created idx_record_payload_gin");
    }
}
