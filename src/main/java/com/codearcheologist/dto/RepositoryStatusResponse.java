package com.codearcheologist.dto;

/**
 * Response payload for {@code GET /api/repositories/status}.
 * {@code repositoryUrl} is retained alongside {@code indexed}, {@code repository}, and
 * {@code activeJob} for backward compatibility with v1 callers.
 */
public record RepositoryStatusResponse(
        String repositoryUrl,
        boolean indexed,
        RepositorySummary repository,
        IngestionJobSummary activeJob
) {
}
