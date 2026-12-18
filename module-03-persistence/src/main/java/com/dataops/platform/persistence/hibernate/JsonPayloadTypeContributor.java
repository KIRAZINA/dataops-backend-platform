package com.dataops.platform.persistence.hibernate;

import org.hibernate.boot.model.TypeContributions;
import org.hibernate.boot.model.TypeContributor;
import org.hibernate.dialect.Dialect;
import org.hibernate.dialect.PostgreSQLDialect;
import org.hibernate.engine.jdbc.env.spi.JdbcEnvironment;
import org.hibernate.service.ServiceRegistry;

/**
 * Registers {@link JsonPayloadJdbcType} for the current dialect so that
 * {@code persisted_record.payload} validates against H2 {@code TEXT} and
 * PostgreSQL {@code JSONB} alike.
 *
 * <p>Discovered through
 * {@code META-INF/services/org.hibernate.boot.model.TypeContributor}.
 */
public class JsonPayloadTypeContributor implements TypeContributor {

    @Override
    public void contribute(TypeContributions typeContributions, ServiceRegistry serviceRegistry) {
        Dialect dialect = serviceRegistry.getService(JdbcEnvironment.class).getDialect();
        boolean postgres = dialect instanceof PostgreSQLDialect;

        typeContributions.getTypeConfiguration()
                .getJdbcTypeRegistry()
                .addDescriptor(JsonPayloadJdbcType.JSON_PAYLOAD_SQL_TYPE,
                        new JsonPayloadJdbcType(postgres));
    }
}
