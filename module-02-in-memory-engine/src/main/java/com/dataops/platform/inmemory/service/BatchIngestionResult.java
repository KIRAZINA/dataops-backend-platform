package com.dataops.platform.inmemory.service;

import com.dataops.platform.common.exception.ValidationIssue;
import com.dataops.platform.common.model.DataRecord;

import java.util.List;

/**
 * Outcome of a batch ingestion when the data quality gate is in play.
 *
 * <p>{@code records} contains the rows that passed validation and were
 * persisted; {@code quarantined} contains one entry per rejected row. When
 * nothing was rejected, {@code quarantined} is empty and the batch behaves
 * exactly like the pre-gate pipeline.
 *
 * @param records     successfully ingested records (in original row order)
 * @param quarantined rejected rows, each with its quarantine row id and issues
 */
public record BatchIngestionResult(List<DataRecord> records, List<QuarantinedRow> quarantined) {

    public BatchIngestionResult {
        records = records == null ? List.of() : List.copyOf(records);
        quarantined = quarantined == null ? List.of() : List.copyOf(quarantined);
    }

    public boolean hasQuarantine() {
        return !quarantined.isEmpty();
    }

    /** True when every row in the batch was rejected. */
    public boolean allQuarantined() {
        return records.isEmpty() && !quarantined.isEmpty();
    }

    /**
     * One rejected batch row.
     *
     * @param row          1-based row index in the uploaded batch
     * @param quarantineId id of the durable quarantine row
     * @param issues       schema validation issues for this row
     */
    public record QuarantinedRow(int row, Long quarantineId, List<ValidationIssue> issues) {

        public QuarantinedRow {
            issues = issues == null ? List.of() : List.copyOf(issues);
        }
    }
}
