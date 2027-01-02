package com.codearcheologist.controller;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.SQLException;

@RestController
public class HealthController {

    private static final Logger log = LoggerFactory.getLogger(HealthController.class);
    private static final int DB_VALIDATION_TIMEOUT_SECONDS = 2;

    private static final String STATUS_UP = "UP";
    private static final String STATUS_DOWN = "DOWN";
    private static final String STATUS_CONFIGURED = "CONFIGURED";
    private static final String STATUS_MISSING_CONFIG = "MISSING_CONFIG";

    private final ObjectProvider<DataSource> dataSourceProvider;
    private final String pineconeApiKey;
    private final String pineconeIndexName;
    private final String geminiApiKey;
    private final String geminiChatModel;
    private final String githubToken;

    public HealthController(
            ObjectProvider<DataSource> dataSourceProvider,
            @Value("${spring.ai.vectorstore.pinecone.api-key:}") String pineconeApiKey,
            @Value("${spring.ai.vectorstore.pinecone.index-name:}") String pineconeIndexName,
            @Value("${spring.ai.google.genai.api-key:}") String geminiApiKey,
            @Value("${spring.ai.google.genai.chat.model:}") String geminiChatModel,
            @Value("${github.token:}") String githubToken
    ) {
        this.dataSourceProvider = dataSourceProvider;
        this.pineconeApiKey = pineconeApiKey;
        this.pineconeIndexName = pineconeIndexName;
        this.geminiApiKey = geminiApiKey;
        this.geminiChatModel = geminiChatModel;
        this.githubToken = githubToken;
    }

    @GetMapping("/api/health")
    public ResponseEntity<HealthResponse> health() {
        boolean postgresUp = isPostgresUp();

        Components components = new Components(
                new PostgresStatus(postgresUp ? STATUS_UP : STATUS_DOWN),
                new PineconeStatus(
                        isConfigured(pineconeApiKey) ? STATUS_CONFIGURED : STATUS_MISSING_CONFIG,
                        emptyToNull(pineconeIndexName)
                ),
                new GeminiStatus(
                        isConfigured(geminiApiKey) ? STATUS_CONFIGURED : STATUS_MISSING_CONFIG,
                        emptyToNull(geminiChatModel)
                ),
                new GitHubStatus(isConfigured(githubToken))
        );

        HealthResponse body = new HealthResponse(postgresUp ? STATUS_UP : STATUS_DOWN, components);
        HttpStatus status = postgresUp ? HttpStatus.OK : HttpStatus.SERVICE_UNAVAILABLE;
        return ResponseEntity.status(status).body(body);
    }

    private boolean isPostgresUp() {
        DataSource dataSource = dataSourceProvider.getIfAvailable();
        if (dataSource == null) {
            return false;
        }
        try (Connection connection = dataSource.getConnection()) {
            return connection != null && connection.isValid(DB_VALIDATION_TIMEOUT_SECONDS);
        } catch (SQLException | RuntimeException ex) {
            log.warn("PostgreSQL health check failed: {}", ex.getClass().getSimpleName());
            return false;
        }
    }

    private static boolean isConfigured(String value) {
        return value != null && !value.isBlank();
    }

    private static String emptyToNull(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        return value.trim();
    }

    public record HealthResponse(String status, Components components) {
    }

    public record Components(
            PostgresStatus postgres,
            PineconeStatus pinecone,
            GeminiStatus gemini,
            GitHubStatus github
    ) {
    }

    public record PostgresStatus(String status) {
    }

    public record PineconeStatus(String status, String indexName) {
    }

    public record GeminiStatus(String status, String chatModel) {
    }

    public record GitHubStatus(boolean authenticated) {
    }
}
