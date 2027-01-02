package com.codearcheologist.service;

import com.codearcheologist.support.RepositoryUrlNormalizer;
import org.springframework.stereotype.Service;

import java.util.List;

/**
 * Legacy repository file loader retained for v1 callers ({@link RepositoryArchitectureService}
 * and {@link CodeFlowAnalysisService}) until M2-07 migrates them to PostgreSQL snapshots.
 *
 * <p>The unbounded in-memory {@code ConcurrentHashMap} cache from v1 has been removed;
 * persistent snapshot caching now lives in PostgreSQL ({@code repository_files}).</p>
 */
@Service
public class RepositoryIngestionService {

    private final GitHubRepositoryService repositoryService;
    private final GitHubContentService contentService;

    public RepositoryIngestionService(
            GitHubRepositoryService repositoryService,
            GitHubContentService contentService
    ) {
        this.repositoryService = repositoryService;
        this.contentService = contentService;
    }

    public List<RepositoryFile> ingestRepository(String repositoryUrl) {
        RepositoryUrlNormalizer.NormalizedRepositoryUrl normalized =
                RepositoryUrlNormalizer.normalize(repositoryUrl);

        String branch = repositoryService.getRepositoryMetadata(normalized.canonicalUrl())
                .defaultBranch();

        return contentService
                .getRepositoryContents(normalized.owner(), normalized.name(), branch)
                .stream()
                .map(file -> new RepositoryFile(file.path(), file.content()))
                .toList();
    }

    public record RepositoryFile(String path, String content) {
    }
}
