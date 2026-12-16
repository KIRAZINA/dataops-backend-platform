package com.dataops.platform.inmemory.service;

import com.dataops.platform.common.model.DataRecord;

/**
 * Outcome of a single-record ingestion.
 *
 * @param record       the newly persisted record, or the record previously
 *                     stored for the same {@code (source, idempotencyKey)}.
 * @param deduplicated {@code true} when the request replayed an existing
 *                     idempotency key and nothing new was persisted.
 */
public record IngestionResult(DataRecord record, boolean deduplicated) {

    public static IngestionResult created(DataRecord record) {
        return new IngestionResult(record, false);
    }

    public static IngestionResult replayed(DataRecord record) {
        return new IngestionResult(record, true);
    }
}
