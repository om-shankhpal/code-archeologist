package com.codearcheologist.service;

import com.codearcheologist.support.RepositoryUrlNormalizer;
import tools.jackson.databind.JsonNode;
import org.springframework.http.HttpHeaders;
import org.springframework.web.client.RestClient;
import org.springframework.stereotype.Service;

@Service
public class GitHubRepositoryService {

    private final RestClient restClient;

    public GitHubRepositoryService(RestClient.Builder builder) {
        this.restClient = builder
                .baseUrl("https://api.github.com")
                .defaultHeader(HttpHeaders.ACCEPT, "application/vnd.github+json")
                .defaultHeader(HttpHeaders.USER_AGENT, "Code-Archeologist")
                .build();
    }

    public String getDefaultBranch(String repositoryUrl) {

        RepositoryUrlNormalizer.NormalizedRepositoryUrl normalized =
                RepositoryUrlNormalizer.normalize(repositoryUrl);

        JsonNode response = restClient.get()
                .uri("/repos/{owner}/{repository}", normalized.owner(), normalized.name())
                .retrieve()
                .body(JsonNode.class);

        if (response == null || response.path("default_branch").isMissingNode()) {
            throw new IllegalStateException("Could not retrieve the repository's default branch.");
        }

        return response.get("default_branch").asText();
    }
}