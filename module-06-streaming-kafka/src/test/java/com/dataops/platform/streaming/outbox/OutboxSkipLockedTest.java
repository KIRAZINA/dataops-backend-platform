package com.dataops.platform.streaming.outbox;

import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.data.domain.PageRequest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.TestPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import javax.sql.DataSource;
import java.time.LocalDateTime;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Verifies that {@link OutboxRepository#findBatchForUpdate} issues the explicit
 * native {@code FOR UPDATE SKIP LOCKED} query on H2, and that a second
 * transaction skips rows locked by the first without blocking or deadlocking.
 */
@DataJpaTest
@ActiveProfiles("test")
@TestPropertySource(properties = {
        "spring.jpa.properties.hibernate.session_factory.statement_inspector="
                + "com.dataops.platform.streaming.outbox.CapturingStatementInspector"
})
@DisplayName("OutboxRepository FOR UPDATE SKIP LOCKED polling")
class OutboxSkipLockedTest {

    @Autowired
    private OutboxRepository outboxRepository;

    @Autowired
    private PlatformTransactionManager transactionManager;

    @Autowired
    private DataSource dataSource;

    @PersistenceContext
    private EntityManager em;

    private static OutboxEvent pending(String aggregateId) {
        return OutboxEvent.builder()
                .aggregateId(aggregateId)
                .eventType("DATA_RECORD_INGESTED")
                .payload("{\"aggregateId\":\"" + aggregateId + "\"}")
                .status(OutboxStatus.PENDING)
                .retries(0)
                .build();
    }

    private List<Long> seedWithDistinctTimestamps(TransactionTemplate template, String... aggregateIds) {
        LocalDateTime base = LocalDateTime.of(2026, 1, 1, 0, 0, 0);
        return template.execute(status -> {
            outboxRepository.deleteAllInBatch();
            List<OutboxEvent> saved = outboxRepository.saveAllAndFlush(
                    Arrays.stream(aggregateIds).map(OutboxSkipLockedTest::pending).toList());
            for (int i = 0; i < saved.size(); i++) {
                em.createNativeQuery("UPDATE outbox_event SET created_at = :ts WHERE id = :id")
                        .setParameter("ts", base.plusSeconds(i + 1L))
                        .setParameter("id", saved.get(i).getId())
                        .executeUpdate();
            }
            em.clear();
            return saved.stream().map(OutboxEvent::getId).toList();
        });
    }

    @Test
    @DisplayName("generated SQL contains FOR UPDATE SKIP LOCKED")
    void generatesSkipLockedSql() {
        TransactionTemplate template = new TransactionTemplate(transactionManager);
        List<Long> ids = template.execute(status -> {
            outboxRepository.deleteAllInBatch();
            List<OutboxEvent> saved = outboxRepository.saveAllAndFlush(
                    List.of(pending("sql-check")));
            em.flush();
            em.clear();
            return saved.stream().map(OutboxEvent::getId).toList();
        });

        CapturingStatementInspector.clear();
        List<OutboxEvent> batch = template.execute(status ->
                outboxRepository.findBatchForUpdate(OutboxStatus.PENDING, PageRequest.of(0, 10)));

        assertTrue(batch != null && batch.size() == 1);
        assertEquals(ids.get(0), batch.get(0).getId());

        String selectSql = CapturingStatementInspector.statements().stream()
                .filter(sql -> sql.toLowerCase(Locale.ROOT).contains("from outbox_event"))
                .findFirst()
                .orElseThrow(() -> new AssertionError("No outbox_event SELECT was captured"));
        String normalized = selectSql.toLowerCase(Locale.ROOT).replaceAll("\\s+", " ").trim();
        assertTrue(normalized.contains("for update skip locked"),
                "Expected FOR UPDATE SKIP LOCKED in generated SQL, but was: " + selectSql);
    }

    @Test
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    @DisplayName("polling skips rows locked by another transaction without blocking")
    void skipsRowsLockedByAnotherTransaction() throws Exception {
        TransactionTemplate template = new TransactionTemplate(transactionManager);
        JdbcTemplate jdbcTemplate = new JdbcTemplate(dataSource);
        List<Long> ids = seedWithDistinctTimestamps(template, "oldest", "second", "third");
        assertEquals(3, ids.size());
        long oldestId = ids.get(0);
        long secondId = ids.get(1);
        long thirdId = ids.get(2);

        CountDownLatch firstLocked = new CountDownLatch(1);
        CountDownLatch releaseFirst = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            // Transaction A holds a row lock on the oldest PENDING row. A targeted
            // SELECT ... WHERE id = ? FOR UPDATE is used because H2's
            // ORDER BY + LIMIT + FOR UPDATE query plan locks rows beyond the
            // requested limit; PostgreSQL locks only the returned row.
            Future<?> first = pool.submit(() -> template.executeWithoutResult(status -> {
                jdbcTemplate.queryForList(
                        "SELECT id FROM outbox_event WHERE id = ? FOR UPDATE", oldestId);
                firstLocked.countDown();
                try {
                    releaseFirst.await(10, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }));
            assertTrue(firstLocked.await(5, TimeUnit.SECONDS),
                    "first transaction must acquire its row lock");

            Future<List<Long>> second = pool.submit(() -> template.execute(status ->
                    outboxRepository.findBatchForUpdate(OutboxStatus.PENDING, PageRequest.of(0, 10))
                            .stream().map(OutboxEvent::getId).toList()));

            List<Long> secondBatch = second.get(5, TimeUnit.SECONDS);
            releaseFirst.countDown();
            first.get(5, TimeUnit.SECONDS);

            assertFalse(secondBatch.contains(oldestId),
                    "second transaction must skip the row locked by the first: " + secondBatch);
            assertEquals(List.of(secondId, thirdId), secondBatch,
                    "second transaction must receive the remaining unlocked PENDING rows oldest-first");
        } finally {
            releaseFirst.countDown();
            pool.shutdownNow();
            pool.awaitTermination(5, TimeUnit.SECONDS);
            template.executeWithoutResult(status -> outboxRepository.deleteAllInBatch());
        }
    }
}
