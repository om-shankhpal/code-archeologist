package com.codearcheologist.service;

import com.codearcheologist.config.RestClientConfig;
import com.codearcheologist.exception.ApiException;
import com.codearcheologist.exception.ErrorCode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;

import java.net.SocketTimeoutException;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.header;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.headerDoesNotExist;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.method;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withException;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withStatus;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

class GitHubRepositoryServiceTest {

    private static final String SAMPLE_SHA = "0123456789abcdef0123456789abcdef01234567";

    @Test
    void resolvesNormalizedDefaultBranchAndLatestCommitShaWithoutToken() {
        RestClient.Builder builder = RestClient.builder();
        RestClientConfig.applyGitHubBearerHeader(builder, "");
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
        GitHubRepositoryService service = new GitHubRepositoryService(builder);

        server.expect(requestTo("https://api.github.com/repos/Owner/Repo"))
                .andExpect(method(HttpMethod.GET))
                .andExpect(headerDoesNotExist(HttpHeaders.AUTHORIZATION))
                .andExpect(header(HttpHeaders.ACCEPT, "application/vnd.github+json"))
                .andRespond(withSuccess(
                        "{\"default_branch\":\"main\",\"private\":false}",
                        MediaType.APPLICATION_JSON
                ));

        server.expect(requestTo("https://api.github.com/repos/Owner/Repo/branches/main"))
                .andExpect(method(HttpMethod.GET))
                .andExpect(headerDoesNotExist(HttpHeaders.AUTHORIZATION))
                .andRespond(withSuccess(
                        "{\"commit\":{\"sha\":\"" + SAMPLE_SHA + "\"}}",
                        MediaType.APPLICATION_JSON
                ));

        GitHubRepositoryService.GitHubRepoMetadata metadata =
                service.getRepositoryMetadata("http://www.github.com/Owner/Repo.git/");

        assertThat(metadata.defaultBranch()).isEqualTo("main");
        assertThat(metadata.latestCommitSha()).isEqualTo(SAMPLE_SHA);
        server.verify();
    }

    @Test
    void sendsBearerTokenWhenConfiguredAndSupportsBackwardCompatibleGetDefaultBranch() {
        RestClient.Builder builder = RestClient.builder();
        RestClientConfig.applyGitHubBearerHeader(builder, "ghp_secret_token_value");
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
        GitHubRepositoryService service = new GitHubRepositoryService(builder);

        server.expect(requestTo("https://api.github.com/repos/acme/service"))
                .andExpect(header(HttpHeaders.AUTHORIZATION, "Bearer ghp_secret_token_value"))
                .andRespond(withSuccess(
                        "{\"default_branch\":\"release/1.0\",\"private\":false}",
                        MediaType.APPLICATION_JSON
                ));

        server.expect(requestTo("https://api.github.com/repos/acme/service/branches/release%2F1.0"))
                .andExpect(header(HttpHeaders.AUTHORIZATION, "Bearer ghp_secret_token_value"))
                .andRespond(withSuccess(
                        "{\"commit\":{\"sha\":\"" + SAMPLE_SHA + "\"}}",
                        MediaType.APPLICATION_JSON
                ));

        String defaultBranch = service.getDefaultBranch("https://github.com/acme/service");

        assertThat(defaultBranch).isEqualTo("release/1.0");
        server.verify();
    }

    @ParameterizedTest
    @ValueSource(ints = {403, 429})
    void translates403And429ToGitHubRateLimitedWithoutLeakingTokenOrBody(int statusCode) {
        RestClient.Builder builder = RestClient.builder();
        RestClientConfig.applyGitHubBearerHeader(builder, "ghp_super_secret");
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
        GitHubRepositoryService service = new GitHubRepositoryService(builder);

        server.expect(requestTo("https://api.github.com/repos/acme/service"))
                .andRespond(withStatus(HttpStatus.valueOf(statusCode))
                        .contentType(MediaType.APPLICATION_JSON)
                        .body("{\"message\":\"internal-upstream-secret-detail ghp_super_secret\"}"));

        assertThatThrownBy(() -> service.getRepositoryMetadata("https://github.com/acme/service"))
                .isInstanceOf(ApiException.class)
                .satisfies(ex -> {
                    ApiException apiEx = (ApiException) ex;
                    assertThat(apiEx.getErrorCode()).isEqualTo(ErrorCode.GITHUB_RATE_LIMITED);
                    assertThat(apiEx.getMessage())
                            .doesNotContain("ghp_super_secret")
                            .doesNotContain("internal-upstream-secret-detail");
                });

        server.verify();
    }

    @ParameterizedTest
    @ValueSource(ints = {401, 404, 409, 500, 503})
    void translatesUnavailableAndEmptyRepoErrorsWithoutLeakingBody(int statusCode) {
        RestClient.Builder builder = RestClient.builder();
        RestClientConfig.applyGitHubBearerHeader(builder, "ghp_super_secret");
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
        GitHubRepositoryService service = new GitHubRepositoryService(builder);

        server.expect(requestTo("https://api.github.com/repos/acme/missing"))
                .andRespond(withStatus(HttpStatus.valueOf(statusCode))
                        .contentType(MediaType.APPLICATION_JSON)
                        .body("{\"message\":\"raw-upstream-body ghp_super_secret\"}"));

        assertThatThrownBy(() -> service.getRepositoryMetadata("https://github.com/acme/missing"))
                .isInstanceOf(ApiException.class)
                .satisfies(ex -> {
                    ApiException apiEx = (ApiException) ex;
                    assertThat(apiEx.getErrorCode()).isEqualTo(ErrorCode.GITHUB_REPO_UNAVAILABLE);
                    assertThat(apiEx.getMessage())
                            .doesNotContain("ghp_super_secret")
                            .doesNotContain("raw-upstream-body");
                    if (statusCode == 409) {
                        assertThat(apiEx.getMessage()).containsIgnoringCase("empty");
                    }
                });

        server.verify();
    }

    @Test
    void rejectsPrivateRepositoryEvenWhenTokenCanReadIt() {
        RestClient.Builder builder = RestClient.builder();
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
        GitHubRepositoryService service = new GitHubRepositoryService(builder);

        server.expect(requestTo("https://api.github.com/repos/acme/private-repo"))
                .andRespond(withSuccess(
                        "{\"default_branch\":\"main\",\"private\":true}",
                        MediaType.APPLICATION_JSON
                ));

        assertThatThrownBy(() -> service.getRepositoryMetadata("https://github.com/acme/private-repo"))
                .isInstanceOf(ApiException.class)
                .satisfies(ex -> {
                    ApiException apiEx = (ApiException) ex;
                    assertThat(apiEx.getErrorCode()).isEqualTo(ErrorCode.GITHUB_REPO_UNAVAILABLE);
                    assertThat(apiEx.getMessage()).containsIgnoringCase("public");
                });

        server.verify();
    }

    @Test
    void rejectsInvalidCommitShaAndMissingDefaultBranch() {
        RestClient.Builder builder = RestClient.builder();
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
        GitHubRepositoryService service = new GitHubRepositoryService(builder);

        server.expect(requestTo("https://api.github.com/repos/acme/no-branch"))
                .andRespond(withSuccess("{\"private\":false}", MediaType.APPLICATION_JSON));

        assertThatThrownBy(() -> service.getRepositoryMetadata("https://github.com/acme/no-branch"))
                .isInstanceOf(ApiException.class)
                .extracting(ex -> ((ApiException) ex).getErrorCode())
                .isEqualTo(ErrorCode.GITHUB_REPO_UNAVAILABLE);

        server.verify();
        server.reset();

        server.expect(requestTo("https://api.github.com/repos/acme/bad-sha"))
                .andRespond(withSuccess(
                        "{\"default_branch\":\"main\",\"private\":false}",
                        MediaType.APPLICATION_JSON
                ));
        server.expect(requestTo("https://api.github.com/repos/acme/bad-sha/branches/main"))
                .andRespond(withSuccess(
                        "{\"commit\":{\"sha\":\"../escape\"}}",
                        MediaType.APPLICATION_JSON
                ));

        assertThatThrownBy(() -> service.getRepositoryMetadata("https://github.com/acme/bad-sha"))
                .isInstanceOf(ApiException.class)
                .extracting(ex -> ((ApiException) ex).getErrorCode())
                .isEqualTo(ErrorCode.GITHUB_REPO_UNAVAILABLE);

        server.verify();
    }

    @Test
    void translatesNetworkTimeoutToGitHubRepoUnavailable() {
        RestClient.Builder builder = RestClient.builder();
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
        GitHubRepositoryService service = new GitHubRepositoryService(builder);

        server.expect(requestTo("https://api.github.com/repos/acme/slow"))
                .andRespond(withException(new SocketTimeoutException("read timed out")));

        assertThatThrownBy(() -> service.getRepositoryMetadata("https://github.com/acme/slow"))
                .isInstanceOf(ApiException.class)
                .satisfies(ex -> {
                    ApiException apiEx = (ApiException) ex;
                    assertThat(apiEx.getErrorCode()).isEqualTo(ErrorCode.GITHUB_REPO_UNAVAILABLE);
                    assertThat(apiEx.getMessage()).doesNotContain("read timed out");
                });

        server.verify();
    }

    @Test
    void rejectsInvalidUrlBeforeCallingGitHub() {
        RestClient.Builder builder = RestClient.builder();
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
        GitHubRepositoryService service = new GitHubRepositoryService(builder);

        assertThatThrownBy(() -> service.getRepositoryMetadata("https://gitlab.com/acme/service"))
                .isInstanceOf(ApiException.class)
                .extracting(ex -> ((ApiException) ex).getErrorCode())
                .isEqualTo(ErrorCode.INVALID_REPOSITORY_URL);

        server.verify();
    }
}
