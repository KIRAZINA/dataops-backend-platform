package com.dataops.platform.persistence.entity;

/**
 * Lifecycle of a payload that failed the active JSON Schema for its
 * {@code (source, type)} pair.
 *
 * <p>Quarantined rows are never visible to normal record consumers; they live
 * in their own table until an operator re-runs them against a fixed schema
 * ({@link #REPLAYED}) or discards them ({@link #DISCARDED}).
 */
public enum QuarantineStatus {

    /** Failed schema validation and is awaiting replay or discard. */
    QUARANTINED,

    /** Passed validation on replay and was ingested into {@code persisted_record}. */
    REPLAYED,

    /** Deliberately dropped by an operator without being ingested. */
    DISCARDED
}
