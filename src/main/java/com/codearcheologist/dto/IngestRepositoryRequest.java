package com.codearcheologist.dto;

import jakarta.validation.constraints.NotBlank;

public record IngestRepositoryRequest(
        @NotBlank(message = "GitHub repository URL is required")
        String repositoryUrl,
        Boolean forceReindex
) {
    public boolean forceReindexOrDefault() {
        return Boolean.TRUE.equals(forceReindex);
    }
}
