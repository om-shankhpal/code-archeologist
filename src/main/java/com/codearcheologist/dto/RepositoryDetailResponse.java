package com.codearcheologist.dto;

import com.codearcheologist.model.IndexedRepository;
import com.codearcheologist.model.RepositoryStatus;

import java.time.Instant;
import java.util.Map;
import java.util.UUID;

/**
 * Detailed repository summary returned by {@code GET /api/repositories/{id}}.
 * {@code strata} is a placeholder empty map until M2-03 populates persisted stratum counts.
 */
public record RepositoryDetailResponse(
        UUID id,
        String slug,
        String owner,
        String name,
        String canonicalUrl,
        String defaultBranch,
        String latestCommitSha,
        RepositoryStatus status,
        int totalFiles,
        int totalChunks,
        int totalNodes,
        int totalEdges,
        boolean isTruncated,
        Instant lastIndexedAt,
        Instant createdAt,
        Instant updatedAt,
        Map<String, Integer> strata
) {
    public static RepositoryDetailResponse from(IndexedRepository repository, Map<String, Integer> strata) {
        return new RepositoryDetailResponse(
                repository.getId(),
                repository.getSlug(),
                repository.getOwner(),
                repository.getName(),
                repository.getCanonicalUrl(),
                repository.getDefaultBranch(),
                repository.getLatestCommitSha(),
                repository.getStatus(),
                repository.getTotalFiles(),
                repository.getTotalChunks(),
                repository.getTotalNodes(),
                repository.getTotalEdges(),
                repository.isTruncated(),
                repository.getLastIndexedAt(),
                repository.getCreatedAt(),
                repository.getUpdatedAt(),
                strata == null ? Map.of() : Map.copyOf(strata)
        );
    }
}
