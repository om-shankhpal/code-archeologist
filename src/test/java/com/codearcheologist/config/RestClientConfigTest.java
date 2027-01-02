package com.codearcheologist.config;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.header;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.headerDoesNotExist;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.method;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

class RestClientConfigTest {

    @ParameterizedTest
    @ValueSource(longs = {0L, -1L, -1000L})
    void rejectsNonPositiveConnectTimeout(long connectTimeoutMs) {
        assertThatThrownBy(() -> new RestClientConfig(connectTimeoutMs, 30_000L, ""))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("connect-timeout-ms");
    }

    @ParameterizedTest
    @ValueSource(longs = {0L, -1L, -1000L})
    void rejectsNonPositiveReadTimeout(long readTimeoutMs) {
        assertThatThrownBy(() -> new RestClientConfig(10_000L, readTimeoutMs, ""))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("read-timeout-ms");
    }

    @Test
    void createsValidBuildersWhenTimeoutsArePositive() {
        RestClientConfig config = new RestClientConfig(5_000L, 15_000L, "ghp_sample");

        RestClient.Builder first = config.restClientBuilder();
        RestClient.Builder second = config.githubRestClientBuilder();

        assertThat(first).isNotNull();
        assertThat(second).isNotNull();
        assertThat(first).isNotSameAs(second);
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {"   ", "\t\n"})
    void omitsAuthorizationHeaderWhenGitHubTokenIsBlank(String token) {
        RestClient.Builder builder = RestClient.builder();
        RestClientConfig.applyGitHubBearerHeader(builder, token);

        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
        server.expect(requestTo("https://api.github.com/repos/owner/repo"))
                .andExpect(method(HttpMethod.GET))
                .andExpect(headerDoesNotExist(HttpHeaders.AUTHORIZATION))
                .andRespond(withSuccess("{}", MediaType.APPLICATION_JSON));

        builder.build()
                .get()
                .uri("https://api.github.com/repos/owner/repo")
                .retrieve()
                .body(String.class);

        server.verify();
    }

    @Test
    void addsTrimmedBearerHeaderWhenGitHubTokenIsPresent() {
        RestClient.Builder builder = RestClient.builder();
        RestClientConfig.applyGitHubBearerHeader(builder, "  ghp_test123  ");

        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
        server.expect(requestTo("https://api.github.com/repos/owner/repo"))
                .andExpect(method(HttpMethod.GET))
                .andExpect(header(HttpHeaders.AUTHORIZATION, "Bearer ghp_test123"))
                .andRespond(withSuccess("{}", MediaType.APPLICATION_JSON));

        builder.build()
                .get()
                .uri("https://api.github.com/repos/owner/repo")
                .retrieve()
                .body(String.class);

        server.verify();
    }
}
