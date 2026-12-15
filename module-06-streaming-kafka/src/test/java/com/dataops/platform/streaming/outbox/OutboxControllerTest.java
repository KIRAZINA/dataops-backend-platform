package com.dataops.platform.streaming.outbox;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.http.ResponseEntity;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.hamcrest.Matchers.hasLength;
import static org.hamcrest.Matchers.hasSize;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@ExtendWith(MockitoExtension.class)
@DisplayName("OutboxController operational API tests")
class OutboxControllerTest {

    @Mock
    private OutboxRepository outboxRepository;

    private MockMvc mockMvc;

    @BeforeEach
    void setUp() {
        OutboxController controller = new OutboxController(outboxRepository);
        mockMvc = MockMvcBuilders.standaloneSetup(controller)
                .setControllerAdvice(new BadRequestAdvice())
                .build();
    }

    private OutboxEvent event(long id, OutboxStatus status, int retries, String payload) {
        return OutboxEvent.builder()
                .id(id)
                .aggregateId("agg-" + id)
                .eventType("RecordIngested")
                .payload(payload)
                .status(status)
                .retries(retries)
                .createdAt(LocalDateTime.now())
                .build();
    }

    // ---------- /stats ----------

    @Test
    @DisplayName("GET /stats returns PENDING, PUBLISHED and FAILED counts")
    void statsReturnsCountsPerStatus() throws Exception {
        when(outboxRepository.countByStatus(OutboxStatus.PENDING)).thenReturn(5L);
        when(outboxRepository.countByStatus(OutboxStatus.PUBLISHED)).thenReturn(11L);
        when(outboxRepository.countByStatus(OutboxStatus.FAILED)).thenReturn(2L);

        mockMvc.perform(get("/api/v1/outbox/stats"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.PENDING").value(5))
                .andExpect(jsonPath("$.PUBLISHED").value(11))
                .andExpect(jsonPath("$.FAILED").value(2));
    }

    // ---------- /failed ----------

    @Test
    @DisplayName("GET /failed returns a page of FAILED events with paging metadata")
    void failedReturnsPagedResponse() throws Exception {
        PageRequest expectedPage = PageRequest.of(0, 20);
        Page<OutboxEvent> page = new PageImpl<>(
                List.of(event(1, OutboxStatus.FAILED, 3, "{\"a\":1}"),
                        event(2, OutboxStatus.FAILED, 3, "{\"b\":2}")),
                expectedPage, 2);
        when(outboxRepository.findByStatusOrderByCreatedAtAsc(eq(OutboxStatus.FAILED), any(Pageable.class)))
                .thenReturn(page);

        mockMvc.perform(get("/api/v1/outbox/failed")
                        .param("page", "0")
                        .param("pageSize", "20"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.content", hasSize(2)))
                .andExpect(jsonPath("$.content[0].id").value(1))
                .andExpect(jsonPath("$.content[0].status").value("FAILED"))
                .andExpect(jsonPath("$.content[1].id").value(2))
                .andExpect(jsonPath("$.page_number").value(0))
                .andExpect(jsonPath("$.page_size").value(20))
                .andExpect(jsonPath("$.total_elements").value(2));
    }

    @Test
    @DisplayName("GET /failed uses the requested page and pageSize")
    void failedHonorsRequestedPage() throws Exception {
        when(outboxRepository.findByStatusOrderByCreatedAtAsc(eq(OutboxStatus.FAILED), any(Pageable.class)))
                .thenReturn(new PageImpl<>(List.of(), PageRequest.of(2, 5), 0));

        mockMvc.perform(get("/api/v1/outbox/failed")
                        .param("page", "2")
                        .param("pageSize", "5"))
                .andExpect(status().isOk());

        ArgumentCaptor<Pageable> captor = ArgumentCaptor.forClass(Pageable.class);
        verify(outboxRepository).findByStatusOrderByCreatedAtAsc(eq(OutboxStatus.FAILED), captor.capture());
        assertEquals(2, captor.getValue().getPageNumber());
        assertEquals(5, captor.getValue().getPageSize());
    }

    @Test
    @DisplayName("GET /failed truncates payloadPreview to 256 characters")
    void failedTruncatesLargePayloads() throws Exception {
        String hugePayload = "x".repeat(5_000);
        when(outboxRepository.findByStatusOrderByCreatedAtAsc(eq(OutboxStatus.FAILED), any(Pageable.class)))
                .thenReturn(new PageImpl<>(
                        List.of(event(1, OutboxStatus.FAILED, 3, hugePayload)),
                        PageRequest.of(0, 20), 1));

        mockMvc.perform(get("/api/v1/outbox/failed"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.content[0].payloadPreview",
                        hasLength(OutboxEventResponse.MAX_PREVIEW_LENGTH)));
    }

    @Test
    @DisplayName("GET /failed rejects a negative page with 400")
    void failedRejectsNegativePage() throws Exception {
        mockMvc.perform(get("/api/v1/outbox/failed").param("page", "-1"))
                .andExpect(status().isBadRequest());
        verify(outboxRepository, never())
                .findByStatusOrderByCreatedAtAsc(any(), any(Pageable.class));
    }

    @Test
    @DisplayName("GET /failed rejects pageSize below 1 with 400")
    void failedRejectsZeroPageSize() throws Exception {
        mockMvc.perform(get("/api/v1/outbox/failed").param("pageSize", "0"))
                .andExpect(status().isBadRequest());
    }

    @Test
    @DisplayName("GET /failed rejects pageSize above 500 with 400")
    void failedRejectsOversizedPageSize() throws Exception {
        mockMvc.perform(get("/api/v1/outbox/failed").param("pageSize", "501"))
                .andExpect(status().isBadRequest());
    }

    // ---------- /{id}/retry ----------

    @Test
    @DisplayName("POST /{id}/retry requeues a FAILED event and resets retries")
    void retryRequeuesFailedEvent() throws Exception {
        OutboxEvent event = event(7, OutboxStatus.FAILED, 3, "{\"a\":1}");
        when(outboxRepository.findById(7L)).thenReturn(Optional.of(event));
        when(outboxRepository.save(event)).thenReturn(event);

        mockMvc.perform(post("/api/v1/outbox/7/retry"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.id").value(7))
                .andExpect(jsonPath("$.status").value("PENDING"))
                .andExpect(jsonPath("$.retries").value(0));

        assertEquals(OutboxStatus.PENDING, event.getStatus());
        assertEquals(0, event.getRetries());
        verify(outboxRepository).save(event);
    }

    @Test
    @DisplayName("POST /{id}/retry returns 404 for an unknown id")
    void retryUnknownIdReturns404() throws Exception {
        when(outboxRepository.findById(99L)).thenReturn(Optional.empty());

        mockMvc.perform(post("/api/v1/outbox/99/retry"))
                .andExpect(status().isNotFound());

        verify(outboxRepository, never()).save(any());
    }

    @Test
    @DisplayName("POST /{id}/retry returns 400 for a non-FAILED event")
    void retryNonFailedEventReturns400() throws Exception {
        OutboxEvent event = event(3, OutboxStatus.PENDING, 1, "{\"a\":1}");
        when(outboxRepository.findById(3L)).thenReturn(Optional.of(event));

        mockMvc.perform(post("/api/v1/outbox/3/retry"))
                .andExpect(status().isBadRequest());

        verify(outboxRepository, never()).save(any());
        assertEquals(OutboxStatus.PENDING, event.getStatus(), "event must be left untouched");
    }

    // ---------- /failed/retry ----------

    @Test
    @DisplayName("POST /failed/retry requeues every FAILED event and reports the count")
    void retryAllFailedReportsRequeuedCount() throws Exception {
        when(outboxRepository.resetAllFailedToPending()).thenReturn(4);

        mockMvc.perform(post("/api/v1/outbox/failed/retry"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.requeued").value(4));

        verify(outboxRepository).resetAllFailedToPending();
    }

    /**
     * Mirrors the monolith's global {@code IllegalArgumentException -> 400}
     * mapping without creating a dependency from module-06 to module-07.
     */
    @RestControllerAdvice
    static class BadRequestAdvice {

        @ExceptionHandler(IllegalArgumentException.class)
        ResponseEntity<Map<String, Object>> handle(IllegalArgumentException ex) {
            return ResponseEntity.badRequest()
                    .body(Map.of("error", "Bad Request", "message", ex.getMessage()));
        }
    }
}
