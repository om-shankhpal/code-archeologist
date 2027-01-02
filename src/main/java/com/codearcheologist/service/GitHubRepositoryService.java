package com.codearcheologist.service;

import com.codearcheologist.exception.ApiException;
import com.codearcheologist.exception.ErrorCode;
import com.codearcheologist.support.RepositoryUrlNormalizer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpStatusCode;
import org.springframework.stereotype.Service;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestClientResponseException;
import tools.jackson.databind.JsonNode;

import java.util.regex.Pattern;

/**
 * Fetches lightweight repository metadata (default branch and latest commit SHA)
 * from the GitHub REST API using normalized repository coordinates and optional
 * bearer-token authentication.
 */
@Service
public class GitHubRepositoryService {

    private static final Logger log = LoggerFactory.getLogger(GitHubRepositoryService.class);
    private static final Pattern COMMIT_SHA_PATTERN = Pattern.compile("^[0-9a-fA-F]{7,64}$");

    private final RestClient restClient;

    public GitHubRepositoryService(@Qualifier("githubRestClientBuilder") RestClient.Builder builder) {
        this.restClient = builder
                .baseUrl("https://api.github.com")
                .defaultHeader(HttpHeaders.ACCEPT, "application/vnd.github+json")
                .defaultHeader(HttpHeaders.USER_AGENT, "Code-Archeologist")
                .defaultHeader("X-GitHub-Api-Version", "2022-11-28")
                .build();
    }

    /**
     * Resolves the repository's default branch and HEAD commit SHA on that branch.
     *
     * @param repositoryUrl user- or client-supplied public GitHub repository URL
     * @return resolved {@link GitHubRepoMetadata}
     * @throws ApiException with {@link ErrorCode#INVALID_REPOSITORY_URL},
     *                      {@link ErrorCode#GITHUB_RATE_LIMITED}, or
     *                      {@link ErrorCode#GITHUB_REPO_UNAVAILABLE}
     */
    public GitHubRepoMetadata getRepositoryMetadata(String repositoryUrl) {
        RepositoryUrlNormalizer.NormalizedRepositoryUrl normalized =
                RepositoryUrlNormalizer.normalize(repositoryUrl);

        JsonNode repoResponse = getJson(
                "/repos/{owner}/{repository}",
                normalized.owner(),
                normalized.name()
        );

        if (repoResponse == null || repoResponse.isNull()) {
            throw new ApiException(
                    ErrorCode.GITHUB_REPO_UNAVAILABLE,
                    "Could not retrieve repository metadata from GitHub."
            );
        }

        if (repoResponse.path("private").asBoolean(false)) {
            throw new ApiException(
                    ErrorCode.GITHUB_REPO_UNAVAILABLE,
                    "Only public GitHub repositories are supported."
            );
        }

        String defaultBranch = extractNonBlankText(repoResponse, "default_branch");
        if (defaultBranch == null) {
            throw new ApiException(
                    ErrorCode.GITHUB_REPO_UNAVAILABLE,
                    "Could not retrieve the repository's default branch."
            );
        }

        JsonNode branchResponse = getJson(
                "/repos/{owner}/{repository}/branches/{branch}",
                normalized.owner(),
                normalized.name(),
                defaultBranch
        );

        String latestCommitSha = branchResponse == null
                ? null
                : extractNonBlankText(branchResponse.path("commit"), "sha");

        if (latestCommitSha == null || !COMMIT_SHA_PATTERN.matcher(latestCommitSha).matches()) {
            throw new ApiException(
                    ErrorCode.GITHUB_REPO_UNAVAILABLE,
                    "Could not retrieve a valid latest commit SHA for the repository."
            );
        }

        return new GitHubRepoMetadata(defaultBranch, latestCommitSha);
    }

    /**
     * Returns the repository's default branch. Retained for backward compatibility with v1 callers.
     *
     * @param repositoryUrl user- or client-supplied public GitHub repository URL
     * @return default branch name
     */
    public String getDefaultBranch(String repositoryUrl) {
        return getRepositoryMetadata(repositoryUrl).defaultBranch();
    }

    private JsonNode getJson(String uriTemplate, Object... uriVariables) {
        try {
            return restClient.get()
                    .uri(uriTemplate, uriVariables)
                    .retrieve()
                    .body(JsonNode.class);
        } catch (RestClientResponseException ex) {
            throw translateHttpError(ex.getStatusCode());
        } catch (ResourceAccessException ex) {
            log.warn("Unable to reach GitHub API ({})", ex.getClass().getSimpleName());
            throw new ApiException(
                    ErrorCode.GITHUB_REPO_UNAVAILABLE,
                    "Unable to reach GitHub right now. Please try again later."
            );
        } catch (RestClientException ex) {
            log.warn("Unexpected GitHub API client error ({})", ex.getClass().getSimpleName());
            throw new ApiException(
                    ErrorCode.GITHUB_REPO_UNAVAILABLE,
                    "GitHub returned an unexpected response."
            );
        }
    }

    static ApiException translateHttpError(HttpStatusCode statusCode) {
        int status = statusCode.value();
        log.warn("GitHub request failed with HTTP status {}", status);

        if (status == HttpStatus.TOO_MANY_REQUESTS.value()) {
            return new ApiException(
                    ErrorCode.GITHUB_RATE_LIMITED,
                    "GitHub API rate limit exceeded. Configure GITHUB_TOKEN or try again later."
            );
        }
        if (status == HttpStatus.FORBIDDEN.value()) {
            return new ApiException(
                    ErrorCode.GITHUB_RATE_LIMITED,
                    "GitHub API rate limit or access limit reached. Configure GITHUB_TOKEN or try again later."
            );
        }
        if (status == HttpStatus.NOT_FOUND.value()) {
            return new ApiException(
                    ErrorCode.GITHUB_REPO_UNAVAILABLE,
                    "GitHub repository or branch was not found or is not publicly accessible."
            );
        }
        if (status == HttpStatus.CONFLICT.value()) {
            return new ApiException(
                    ErrorCode.GITHUB_REPO_UNAVAILABLE,
                    "GitHub repository is empty or has no commits yet."
            );
        }
        if (status == HttpStatus.UNAUTHORIZED.value()) {
            return new ApiException(
                    ErrorCode.GITHUB_REPO_UNAVAILABLE,
                    "GitHub authentication failed. Verify your GITHUB_TOKEN configuration."
            );
        }
        return new ApiException(
                ErrorCode.GITHUB_REPO_UNAVAILABLE,
                "GitHub request failed (HTTP " + status + ")."
        );
    }

    private static String extractNonBlankText(JsonNode node, String fieldName) {
        if (node == null || node.isMissingNode() || node.isNull()) {
            return null;
        }
        JsonNode field = node.path(fieldName);
        if (field.isMissingNode() || field.isNull() || !field.isString()) {
            return null;
        }
        String value = field.asString().trim();
        return value.isEmpty() ? null : value;
    }

    public record GitHubRepoMetadata(String defaultBranch, String latestCommitSha) {
    }
}
