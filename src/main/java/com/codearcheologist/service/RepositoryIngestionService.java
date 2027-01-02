
package com.codearcheologist.service;

import com.codearcheologist.support.RepositoryUrlNormalizer;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

@Service
public class RepositoryIngestionService {

    private static final long CACHE_DURATION_MS =
            30 * 60 * 1000L;

    private final GitHubRepositoryService repositoryService;
    private final GitHubContentService contentService;

    private final Map<String, CachedRepository> cache =
            new ConcurrentHashMap<>();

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

        String branch = repositoryService.getDefaultBranch(normalized.canonicalUrl());

        String cacheKey = normalized.slug() + "/" + branch;

        CachedRepository cached = cache.get(cacheKey);

        if (cached != null
                && System.currentTimeMillis() - cached.cachedAt()
                < CACHE_DURATION_MS) {
            return cached.files();
        }

        List<RepositoryFile> files = contentService
                .getRepositoryContents(normalized.owner(), normalized.name(), branch)
                .stream()
                .map(file -> new RepositoryFile(
                        file.path(),
                        file.content()
                ))
                .toList();

        cache.put(cacheKey, new CachedRepository(
                files,
                System.currentTimeMillis()
        ));

        return files;
    }

    private record CachedRepository(
            List<RepositoryFile> files,
            long cachedAt
    ) {
    }

    public record RepositoryFile(String path, String content) {
    }
}
