package com.codearcheologist.dto;

import com.codearcheologist.model.IndexedRepository;
import com.codearcheologist.model.RepositoryStatus;

import java.time.Instant;
import java.util.UUID;

public record RepositorySummary(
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
        Instant updatedAt
) {
    public static RepositorySummary from(IndexedRepository repository) {
        return new RepositorySummary(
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
                repository.getUpdatedAt()
        );
    }
}
