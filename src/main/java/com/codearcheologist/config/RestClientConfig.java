package com.codearcheologist.config;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.beans.factory.config.ConfigurableBeanFactory;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Primary;
import org.springframework.context.annotation.Scope;
import org.springframework.http.HttpHeaders;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.web.client.RestClient;

import java.net.http.HttpClient;
import java.time.Duration;

@Configuration
public class RestClientConfig {

    private final long connectTimeoutMs;
    private final long readTimeoutMs;
    private final String githubToken;

    public RestClientConfig(
            @Value("${rest.connect-timeout-ms:10000}") long connectTimeoutMs,
            @Value("${rest.read-timeout-ms:30000}") long readTimeoutMs,
            @Value("${github.token:}") String githubToken
    ) {
        if (connectTimeoutMs <= 0) {
            throw new IllegalArgumentException("rest.connect-timeout-ms must be positive.");
        }
        if (readTimeoutMs <= 0) {
            throw new IllegalArgumentException("rest.read-timeout-ms must be positive.");
        }
        this.connectTimeoutMs = connectTimeoutMs;
        this.readTimeoutMs = readTimeoutMs;
        this.githubToken = githubToken;
    }

    @Bean
    @Primary
    @Scope(ConfigurableBeanFactory.SCOPE_PROTOTYPE)
    public RestClient.Builder restClientBuilder() {
        return createTimeoutConfiguredBuilder();
    }

    @Bean("githubRestClientBuilder")
    @Scope(ConfigurableBeanFactory.SCOPE_PROTOTYPE)
    public RestClient.Builder githubRestClientBuilder() {
        RestClient.Builder builder = createTimeoutConfiguredBuilder();
        applyGitHubBearerHeader(builder, githubToken);
        return builder;
    }

    public static RestClient.Builder applyGitHubBearerHeader(RestClient.Builder builder, String token) {
        if (token != null && !token.isBlank()) {
            builder.defaultHeader(HttpHeaders.AUTHORIZATION, "Bearer " + token.trim());
        }
        return builder;
    }

    private RestClient.Builder createTimeoutConfiguredBuilder() {
        HttpClient httpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofMillis(connectTimeoutMs))
                .followRedirects(HttpClient.Redirect.NORMAL)
                .build();

        JdkClientHttpRequestFactory requestFactory = new JdkClientHttpRequestFactory(httpClient);
        requestFactory.setReadTimeout(Duration.ofMillis(readTimeoutMs));

        return RestClient.builder().requestFactory(requestFactory);
    }
}
