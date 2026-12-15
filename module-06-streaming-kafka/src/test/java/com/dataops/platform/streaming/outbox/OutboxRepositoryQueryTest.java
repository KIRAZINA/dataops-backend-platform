package com.dataops.platform.streaming.outbox;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.test.context.ActiveProfiles;

import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * H2-backed verification of the {@link OutboxRepository} queries used by the
 * monitoring/DLQ endpoints. The controller test mocks the repository, so this
 * test is what proves the derived queries and the bulk requeue JPQL are valid
 * and behave as the API contract claims.
 */
@DataJpaTest
@ActiveProfiles("test")
@DisplayName("OutboxRepository monitoring and DLQ queries")
class OutboxRepositoryQueryTest {

    @Autowired
    private OutboxRepository outboxRepository;

    @PersistenceContext
    private EntityManager em;

    private OutboxEvent event(String aggregateId, OutboxStatus status, int retries) {
        return OutboxEvent.builder()
                .aggregateId(aggregateId)
                .eventType("DATA_RECORD_INGESTED")
                .payload("{\"id\":\"" + aggregateId + "\"}")
                .status(status)
                .retries(retries)
                .build();
    }

    @Test
    @DisplayName("countByStatus counts rows per lifecycle state")
    void countByStatusCountsEachState() {
        outboxRepository.saveAll(List.of(
                event("p1", OutboxStatus.PENDING, 0),
                event("p2", OutboxStatus.PENDING, 1),
                event("ok", OutboxStatus.PUBLISHED, 0),
                event("bad", OutboxStatus.FAILED, 3)));
        em.flush();

        assertEquals(2, outboxRepository.countByStatus(OutboxStatus.PENDING));
        assertEquals(1, outboxRepository.countByStatus(OutboxStatus.PUBLISHED));
        assertEquals(1, outboxRepository.countByStatus(OutboxStatus.FAILED));
    }

    @Test
    @DisplayName("findByStatusOrderByCreatedAtAsc returns only the requested status, oldest first")
    void findByStatusFiltersAndOrders() {
        OutboxEvent bad1 = event("bad1", OutboxStatus.FAILED, 3);
        OutboxEvent bad2 = event("bad2", OutboxStatus.FAILED, 3);
        outboxRepository.saveAll(List.of(bad1, event("ok", OutboxStatus.PUBLISHED, 0), bad2));
        em.flush();

        Page<OutboxEvent> page = outboxRepository.findByStatusOrderByCreatedAtAsc(
                OutboxStatus.FAILED, PageRequest.of(0, 10));

        assertEquals(2, page.getTotalElements());
        assertEquals(2, page.getContent().size());
        assertTrue(page.getContent().stream().allMatch(e -> e.getStatus() == OutboxStatus.FAILED));
        assertTrue(!page.getContent().get(0).getCreatedAt()
                .isAfter(page.getContent().get(1).getCreatedAt()),
                "events must be returned oldest-first");
    }

    @Test
    @DisplayName("resetAllFailedToPending requeues every FAILED row and resets retries")
    void resetAllFailedToPendingRequeuesOnlyFailed() {
        OutboxEvent failed1 = event("bad1", OutboxStatus.FAILED, 3);
        OutboxEvent failed2 = event("bad2", OutboxStatus.FAILED, 5);
        OutboxEvent pending = event("pending", OutboxStatus.PENDING, 1);
        OutboxEvent published = event("ok", OutboxStatus.PUBLISHED, 0);
        outboxRepository.saveAll(List.of(failed1, failed2, pending, published));
        em.flush();

        int requeued = outboxRepository.resetAllFailedToPending();

        assertEquals(2, requeued);
        assertEquals(3, outboxRepository.countByStatus(OutboxStatus.PENDING));
        assertEquals(0, outboxRepository.countByStatus(OutboxStatus.FAILED));
        assertEquals(1, outboxRepository.countByStatus(OutboxStatus.PUBLISHED));

        List<OutboxEvent> requeuedRows = outboxRepository.findAll().stream()
                .filter(e -> e.getAggregateId().equals("bad1") || e.getAggregateId().equals("bad2"))
                .toList();
        assertEquals(2, requeuedRows.size());
        assertTrue(requeuedRows.stream().allMatch(e -> e.getStatus() == OutboxStatus.PENDING));
        assertTrue(requeuedRows.stream().allMatch(e -> e.getRetries() == 0),
                "requeued rows must have their retry counter reset");
    }

    @Test
    @DisplayName("resetAllFailedToPending is a no-op when nothing is FAILED")
    void resetAllFailedToPendingReturnsZeroWhenNoFailures() {
        outboxRepository.saveAll(List.of(
                event("p", OutboxStatus.PENDING, 0),
                event("ok", OutboxStatus.PUBLISHED, 0)));
        em.flush();

        assertEquals(0, outboxRepository.resetAllFailedToPending());
        assertEquals(1, outboxRepository.countByStatus(OutboxStatus.PENDING));
        assertEquals(1, outboxRepository.countByStatus(OutboxStatus.PUBLISHED));
    }
}
