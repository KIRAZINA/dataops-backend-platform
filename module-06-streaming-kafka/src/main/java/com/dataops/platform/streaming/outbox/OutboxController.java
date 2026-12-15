package com.dataops.platform.streaming.outbox;

import com.dataops.platform.common.dto.PagedResponse;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.http.ResponseEntity;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Operational API for the transactional outbox and its dead-letter queue.
 *
 * <p>All routes are under {@code /api/**}, so {@code SecurityConfig}'s
 * {@code ApiKeyAuthFilter} requires a valid {@code X-API-Key} header. The
 * endpoints exist so operators can:
 * <ul>
 *   <li>see how much work is pending, published, or dead-lettered;</li>
 *   <li>page through {@code FAILED} events (oldest first);</li>
 *   <li>requeue a single failed event or every failed event in one action.</li>
 * </ul>
 *
 * <p>Requeueing only resets {@code status} to {@code PENDING} and
 * {@code retries} to {@code 0}; the regular {@code OutboxRelayService} poll
 * then re-attempts delivery on its next tick.
 */
@RestController
@RequestMapping("/api/v1/outbox")
public class OutboxController {

    static final int DEFAULT_PAGE_SIZE = 20;
    static final int MAX_PAGE_SIZE = 500;

    private final OutboxRepository outboxRepository;

    public OutboxController(OutboxRepository outboxRepository) {
        this.outboxRepository = outboxRepository;
    }

    /**
     * Counts per lifecycle state. Kept as a small map (rather than a DTO) so it
     * is trivial to consume from dashboards or {@code curl}.
     */
    @GetMapping("/stats")
    public Map<String, Long> stats() {
        Map<String, Long> stats = new LinkedHashMap<>();
        stats.put(OutboxStatus.PENDING.name(), outboxRepository.countByStatus(OutboxStatus.PENDING));
        stats.put(OutboxStatus.PUBLISHED.name(), outboxRepository.countByStatus(OutboxStatus.PUBLISHED));
        stats.put(OutboxStatus.FAILED.name(), outboxRepository.countByStatus(OutboxStatus.FAILED));
        return stats;
    }

    /**
     * Paginated, oldest-first view of dead-lettered events.
     *
     * @param page     zero-based page index, must be {@code >= 0}
     * @param pageSize page size, must be between {@code 1} and {@code 500}
     */
    @GetMapping("/failed")
    public PagedResponse<OutboxEventResponse> failedEvents(
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "" + DEFAULT_PAGE_SIZE) int pageSize) {

        validatePaging(page, pageSize);

        Page<OutboxEvent> pageResult = outboxRepository.findByStatusOrderByCreatedAtAsc(
                OutboxStatus.FAILED, PageRequest.of(page, pageSize));

        List<OutboxEventResponse> content = pageResult.getContent().stream()
                .map(OutboxEventResponse::from)
                .toList();

        return PagedResponse.of(content, page, pageSize, pageResult.getTotalElements());
    }

    /**
     * Requeue a single dead-lettered event.
     *
     * @return {@code 200} with the updated event, {@code 404} when the id does
     *         not exist, or {@code 400} (via the global handler) when the event
     *         is not currently {@code FAILED}.
     */
    @PostMapping("/{id}/retry")
    @Transactional
    public ResponseEntity<OutboxEventResponse> retry(@PathVariable Long id) {
        OutboxEvent event = outboxRepository.findById(id).orElse(null);
        if (event == null) {
            return ResponseEntity.notFound().build();
        }
        if (event.getStatus() != OutboxStatus.FAILED) {
            throw new IllegalArgumentException(
                    "Outbox event " + id + " is not in FAILED status (current: "
                            + event.getStatus() + ")");
        }
        event.setStatus(OutboxStatus.PENDING);
        event.setRetries(0);
        OutboxEvent saved = outboxRepository.save(event);
        return ResponseEntity.ok(OutboxEventResponse.from(saved));
    }

    /**
     * Requeue every dead-lettered event in one bulk update.
     *
     * @return {@code 200} with {@code {"requeued": <rows updated>}}
     */
    @PostMapping("/failed/retry")
    @Transactional
    public ResponseEntity<Map<String, Integer>> retryAllFailed() {
        int requeued = outboxRepository.resetAllFailedToPending();
        return ResponseEntity.ok(Map.of("requeued", requeued));
    }

    private static void validatePaging(int page, int pageSize) {
        if (page < 0) {
            throw new IllegalArgumentException("page must be >= 0");
        }
        if (pageSize < 1 || pageSize > MAX_PAGE_SIZE) {
            throw new IllegalArgumentException(
                    "pageSize must be between 1 and " + MAX_PAGE_SIZE);
        }
    }
}
