package com.dataops.platform.persistence.hibernate;

import org.hibernate.dialect.PostgreSQLDialect;
import org.hibernate.type.SqlTypes;
import org.hibernate.type.descriptor.ValueBinder;
import org.hibernate.type.descriptor.ValueExtractor;
import org.hibernate.type.descriptor.WrapperOptions;
import org.hibernate.type.descriptor.java.JavaType;
import org.hibernate.type.descriptor.jdbc.BasicBinder;
import org.hibernate.type.descriptor.jdbc.JdbcType;
import org.hibernate.type.descriptor.jdbc.VarcharJdbcType;

import java.sql.CallableStatement;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Types;

/**
 * Hibernate {@link JdbcType} for {@code persisted_record.payload}.
 *
 * <p>The payload is a JSON object rendered as a string by
 * {@link com.dataops.platform.persistence.converter.MapToJsonConverter}. The
 * physical column type differs by database:
 * <ul>
 *   <li>H2 keeps {@code TEXT} / {@code VARCHAR} (Flyway V6 is a no-op), so the
 *       value is read and written as a plain string.</li>
 *   <li>PostgreSQL is migrated to {@code JSONB} (Flyway V6). The SQL type code
 *       is reported as Hibernate's JSON type so {@code ddl-auto=validate}
 *       accepts the column, while writes are bound as PostgreSQL
 *       {@code Types.OTHER} parameters (type OID unspecified) so the server
 *       coerces the JSON text to {@code JSONB} on INSERT/UPDATE.</li>
 * </ul>
 *
 * <p>Hibernate's stock {@code @Convert} + {@code VARCHAR} mapping validates
 * against H2's {@code TEXT} but rejects PostgreSQL's {@code jsonb} (reported
 * as {@code Types#OTHER}); conversely stock {@code @JdbcTypeCode(JSON)}
 * validates against {@code jsonb} but rejects H2 {@code TEXT}. This descriptor
 * is registered per dialect by {@link JsonPayloadTypeContributor} so the same
 * entity validates under {@code ddl-auto=validate} on both databases without
 * changing the JDBC contract of the converter.
 */
public class JsonPayloadJdbcType implements JdbcType {

    /**
     * Application-private SQL type code used as the registration/lookup key by
     * {@link JsonPayloadTypeContributor} and {@code @JdbcTypeCode}. Deliberately
     * outside Hibernate's built-in {@link SqlTypes} range so overriding it
     * never affects other column mappings.
     */
    public static final int JSON_PAYLOAD_SQL_TYPE = 3999;

    private final boolean postgres;

    public JsonPayloadJdbcType(boolean postgres) {
        this.postgres = postgres;
    }

    @Override
    public int getJdbcTypeCode() {
        return postgres ? Types.OTHER : Types.VARCHAR;
    }

    @Override
    public int getDefaultSqlTypeCode() {
        return JSON_PAYLOAD_SQL_TYPE;
    }

    @Override
    public int getDdlTypeCode() {
        return postgres ? SqlTypes.JSON : SqlTypes.VARCHAR;
    }

    @Override
    public String getFriendlyName() {
        return "JSON_PAYLOAD";
    }

    @Override
    public <X> ValueBinder<X> getBinder(JavaType<X> javaType) {
        if (!postgres) {
            return VarcharJdbcType.INSTANCE.getBinder(javaType);
        }
        return new BasicBinder<>(javaType, this) {
            @Override
            protected void doBind(PreparedStatement st, X value, int index, WrapperOptions options)
                    throws SQLException {
                st.setObject(index, value.toString(), Types.OTHER);
            }

            @Override
            protected void doBind(CallableStatement st, X value, String name, WrapperOptions options)
                    throws SQLException {
                st.setObject(name, value.toString(), Types.OTHER);
            }
        };
    }

    @Override
    public <X> ValueExtractor<X> getExtractor(JavaType<X> javaType) {
        if (!postgres) {
            return VarcharJdbcType.INSTANCE.getExtractor(javaType);
        }
        return new ValueExtractor<>() {
            @Override
            @SuppressWarnings("unchecked")
            public X extract(ResultSet rs, int paramIndex, WrapperOptions options) throws SQLException {
                Object raw = rs.getObject(paramIndex);
                return raw == null ? null : (X) raw.toString();
            }

            @Override
            @SuppressWarnings("unchecked")
            public X extract(CallableStatement statement, int index, WrapperOptions options)
                    throws SQLException {
                Object raw = statement.getObject(index);
                return raw == null ? null : (X) raw.toString();
            }

            @Override
            @SuppressWarnings("unchecked")
            public X extract(CallableStatement statement, String name, WrapperOptions options)
                    throws SQLException {
                Object raw = statement.getObject(name);
                return raw == null ? null : (X) raw.toString();
            }
        };
    }

    /**
     * Whether this descriptor is tuned for PostgreSQL's {@code JSONB} handling.
     */
    public boolean isPostgres() {
        return postgres;
    }

    @Override
    public String toString() {
        return "JsonPayloadJdbcType(" + (postgres ? "jsonb" : "varchar") + ")";
    }
}
