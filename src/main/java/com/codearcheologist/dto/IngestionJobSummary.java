package com.codearcheologist.dto;

import com.codearcheologist.model.IngestionJob;
import com.codearcheologist.model.IngestionJobStatus;

import java.time.Instant;
import java.util.UUID;

public record IngestionJobSummary(
        UUID jobId,
        UUID repositoryId,
        String slug,
        String targetCommitSha,
        IngestionJobStatus status,
        String phase,
        boolean forceReindex,
        int filesDiscovered,
        int filesProcessed,
        int filesSkipped,
        int filesUnchanged,
        int chunksTotal,
        int chunksIndexed,
        int vectorsDeleted,
        int warningCount,
        boolean isTruncated,
        String errorMessage,
        Instant startedAt,
        Instant finishedAt,
        Instant createdAt,
        Instant updatedAt
) {
    public static IngestionJobSummary from(IngestionJob job) {
        return new IngestionJobSummary(
                job.getId(),
                job.getRepository().getId(),
                job.getRepository().getSlug(),
                job.getTargetCommitSha(),
                job.getStatus(),
                job.getPhase(),
                job.isForceReindex(),
                job.getFilesDiscovered(),
                job.getFilesProcessed(),
                job.getFilesSkipped(),
                job.getFilesUnchanged(),
                job.getChunksTotal(),
                job.getChunksIndexed(),
                job.getVectorsDeleted(),
                job.getWarningCount(),
                job.isTruncated(),
                job.getErrorMessage(),
                job.getStartedAt(),
                job.getFinishedAt(),
                job.getCreatedAt(),
                job.getUpdatedAt()
        );
    }
}
