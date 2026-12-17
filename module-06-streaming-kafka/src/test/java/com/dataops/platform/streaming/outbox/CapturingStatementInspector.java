package com.dataops.platform.streaming.outbox;

import org.hibernate.resource.jdbc.spi.StatementInspector;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Test-only Hibernate {@link StatementInspector} that records the SQL Hibernate
 * prepares so tests can assert on generated lock clauses (for example
 * {@code FOR UPDATE SKIP LOCKED}).
 */
public class CapturingStatementInspector implements StatementInspector {

    private static final List<String> STATEMENTS = new CopyOnWriteArrayList<>();

    public CapturingStatementInspector() {
    }

    public static void clear() {
        STATEMENTS.clear();
    }

    public static List<String> statements() {
        return List.copyOf(STATEMENTS);
    }

    @Override
    public String inspect(String sql) {
        STATEMENTS.add(sql);
        return sql;
    }
}
