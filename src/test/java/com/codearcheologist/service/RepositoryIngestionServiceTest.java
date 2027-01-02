package com.codearcheologist.service;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class RepositoryIngestionServiceTest {

    @Test
    void doesNotCacheFilesInMemoryBetweenCalls() {
        GitHubRepositoryService repoService = mock(GitHubRepositoryService.class);
        GitHubContentService contentService = mock(GitHubContentService.class);
        RepositoryIngestionService ingestionService =
                new RepositoryIngestionService(repoService, contentService);

        when(repoService.getRepositoryMetadata("https://github.com/Owner/Repo"))
                .thenReturn(new GitHubRepositoryService.GitHubRepoMetadata("main", "abcdef1"));
        when(contentService.getRepositoryContents("Owner", "Repo", "main"))
                .thenReturn(List.of(new GitHubContentService.RepositoryFile("src/App.java", "class App {}")));

        List<RepositoryIngestionService.RepositoryFile> first =
                ingestionService.ingestRepository("http://www.github.com/Owner/Repo.git/");
        List<RepositoryIngestionService.RepositoryFile> second =
                ingestionService.ingestRepository("https://github.com/Owner/Repo");

        assertThat(first).hasSize(1);
        assertThat(second).hasSize(1);
        verify(repoService, times(2)).getRepositoryMetadata("https://github.com/Owner/Repo");
        verify(contentService, times(2)).getRepositoryContents("Owner", "Repo", "main");
    }
}
