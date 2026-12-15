package com.dataops.platform.streaming.outbox;

import java.time.LocalDateTime;

/**
 * Read-only projection of an {@link OutboxEvent} for operational APIs.
 *
 * <p>The full {@code payload} is deliberately not exposed: outbox rows carry
 * the entire serialized {@code DataRecord}, which can be large and may contain
 * user data. A truncated {@code payloadPreview} is enough to identify the event
 * in an admin UI without bloating responses.
 *
 * @param id             row identifier
 * @param aggregateId    originating aggregate/record key
 * @param eventType      event type name
 * @param status         current lifecycle state
 * @param retries        number of failed delivery attempts
 * @param createdAt      insertion timestamp
 * @param payloadPreview first {@link #MAX_PREVIEW_LENGTH} characters of the payload
 */
public record OutboxEventResponse(
        Long id,
        String aggregateId,
        String eventType,
        OutboxStatus status,
        int retries,
        LocalDateTime createdAt,
        String payloadPreview) {

    /** Maximum number of payload characters returned in {@code payloadPreview}. */
    public static final int MAX_PREVIEW_LENGTH = 256;

    private static final String ELLIPSIS = "...";

    public static OutboxEventResponse from(OutboxEvent event) {
        return new OutboxEventResponse(
                event.getId(),
                event.getAggregateId(),
                event.getEventType(),
                event.getStatus(),
                event.getRetries(),
                event.getCreatedAt(),
                truncate(event.getPayload()));
    }

    private static String truncate(String payload) {
        if (payload == null || payload.length() <= MAX_PREVIEW_LENGTH) {
            return payload;
        }
        return payload.substring(0, MAX_PREVIEW_LENGTH - ELLIPSIS.length()) + ELLIPSIS;
    }
}
