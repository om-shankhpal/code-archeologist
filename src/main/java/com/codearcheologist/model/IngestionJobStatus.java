package com.codearcheologist.model;

import java.util.EnumSet;
import java.util.Set;

public enum IngestionJobStatus {
    QUEUED,
    FETCHING,
    PARSING,
    INDEXING,
    READY,
    COMPLETED_WITH_WARNINGS,
    FAILED;

    public static final Set<IngestionJobStatus> ACTIVE_STATUSES =
            EnumSet.of(QUEUED, FETCHING, PARSING, INDEXING);

    public boolean isActive() {
        return ACTIVE_STATUSES.contains(this);
    }
}
