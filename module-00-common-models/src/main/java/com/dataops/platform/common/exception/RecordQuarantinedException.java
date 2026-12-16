package com.dataops.platform.common.exception;

import java.util.List;

/**
 * Thrown when a record is rejected by the data quality gate (JSON Schema
 * validation) and durably stored in the quarantine table.
 *
 * <p>Carries the quarantine row id so the API can tell the producer exactly
 * where the rejected payload now lives, plus the full issue list so the
 * payload can be fixed without guessing.
 */
public class RecordQuarantinedException extends RuntimeException {

    private final Long quarantineId;
    private final String source;
    private final String type;
    private final List<ValidationIssue> issues;

    public RecordQuarantinedException(Long quarantineId, String source, String type,
                                      List<ValidationIssue> issues) {
        super(buildMessage(quarantineId, source, type, issues));
        this.quarantineId = quarantineId;
        this.source = source;
        this.type = type;
        this.issues = issues == null ? List.of() : List.copyOf(issues);
    }

    public Long getQuarantineId() {
        return quarantineId;
    }

    public String getSource() {
        return source;
    }

    public String getType() {
        return type;
    }

    public List<ValidationIssue> getIssues() {
        return issues;
    }

    private static String buildMessage(Long quarantineId, String source, String type,
                                       List<ValidationIssue> issues) {
        int count = issues == null ? 0 : issues.size();
        return "Record for source=" + source + " type=" + type
                + " failed schema validation with " + count + " issue(s)"
                + (quarantineId != null ? " and was quarantined with id=" + quarantineId : "");
    }
}
