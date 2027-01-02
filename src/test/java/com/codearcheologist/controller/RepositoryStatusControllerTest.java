package com.codearcheologist.controller;

import com.codearcheologist.dto.IngestionJobSummary;
import com.codearcheologist.dto.RepositoryDetailResponse;
import com.codearcheologist.dto.RepositoryStatusResponse;
import com.codearcheologist.dto.RepositorySummary;
import com.codearcheologist.exception.ApiException;
import com.codearcheologist.exception.ErrorCode;
import com.codearcheologist.exception.WebErrorAdvice;
import com.codearcheologist.ingestion.IngestionJobOrchestrator;
import com.codearcheologist.model.IngestionJobStatus;
import com.codearcheologist.model.RepositoryStatus;
import com.codearcheologist.service.RepositoryManagementService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@WebMvcTest({RepositoryController.class, RepositoryStatusController.class})
@Import(WebErrorAdvice.class)
@ActiveProfiles("test")
class RepositoryStatusControllerTest {

    @Autowired
    private MockMvc mockMvc;

    @MockitoBean
    private IngestionJobOrchestrator orchestrator;

    @MockitoBean
    private RepositoryManagementService managementService;

    @Test
    void statusReturnsIndexedRepositoryAndOptionalActiveJobFromPostgresService() throws Exception {
        UUID repoId = UUID.randomUUID();
        UUID jobId = UUID.randomUUID();
        Instant now = Instant.parse("2027-01-02T12:00:00Z");

        RepositorySummary summary = new RepositorySummary(
                repoId, "owner/repo", "Owner", "Repo", "https://github.com/Owner/Repo",
                "main", "abc1234", RepositoryStatus.INDEXING, 12, 30, 0, 0, false, now, now, now
        );
        IngestionJobSummary activeJob = new IngestionJobSummary(
                jobId, repoId, "owner/repo", "def5678", IngestionJobStatus.INDEXING,
                "EMBEDDING", false, 12, 4, 0, 8, 20, 10, 0, 0, false, null, now, null, now, now
        );

        when(managementService.getRepositoryStatus("https://github.com/Owner/Repo"))
                .thenReturn(new RepositoryStatusResponse("https://github.com/Owner/Repo", true, summary, activeJob));

        mockMvc.perform(get("/api/repositories/status")
                        .param("repositoryUrl", "https://github.com/Owner/Repo"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.repositoryUrl").value("https://github.com/Owner/Repo"))
                .andExpect(jsonPath("$.indexed").value(true))
                .andExpect(jsonPath("$.repository.id").value(repoId.toString()))
                .andExpect(jsonPath("$.repository.slug").value("owner/repo"))
                .andExpect(jsonPath("$.activeJob.jobId").value(jobId.toString()))
                .andExpect(jsonPath("$.activeJob.phase").value("EMBEDDING"));
    }

    @Test
    void statusReturnsUnindexedWithNullRepositoryAndActiveJob() throws Exception {
        when(managementService.getRepositoryStatus("https://github.com/Owner/NewRepo"))
                .thenReturn(new RepositoryStatusResponse("https://github.com/Owner/NewRepo", false, null, null));

        mockMvc.perform(get("/api/repositories/status")
                        .param("repositoryUrl", "https://github.com/Owner/NewRepo"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.indexed").value(false))
                .andExpect(jsonPath("$.repository").doesNotExist())
                .andExpect(jsonPath("$.activeJob").doesNotExist());
    }

    @Test
    void statusReturns400OnMissingOrInvalidRepositoryUrl() throws Exception {
        mockMvc.perform(get("/api/repositories/status"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("VALIDATION_ERROR"));

        when(managementService.getRepositoryStatus("https://evil.example/a/b"))
                .thenThrow(new ApiException(
                        ErrorCode.INVALID_REPOSITORY_URL,
                        "Only valid public GitHub repository URLs (github.com/owner/repo) are supported.",
                        Map.of("repositoryUrl", "host must be github.com")
                ));

        mockMvc.perform(get("/api/repositories/status")
                        .param("repositoryUrl", "https://evil.example/a/b"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_REPOSITORY_URL"));
    }

    @Test
    void listRepositoriesReturnsOrderedSummaries() throws Exception {
        UUID firstId = UUID.randomUUID();
        UUID secondId = UUID.randomUUID();
        Instant now = Instant.parse("2027-01-02T12:00:00Z");

        when(managementService.listRepositories()).thenReturn(List.of(
                new RepositorySummary(firstId, "owner/first", "Owner", "first",
                        "https://github.com/Owner/first", "main", "sha1",
                        RepositoryStatus.READY, 5, 10, 0, 0, false, now, now, now),
                new RepositorySummary(secondId, "owner/pending", "Owner", "pending",
                        "https://github.com/Owner/pending", "main", null,
                        RepositoryStatus.INDEXING, 0, 0, 0, 0, false, null, now, now)
        ));

        mockMvc.perform(get("/api/repositories"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].id").value(firstId.toString()))
                .andExpect(jsonPath("$[0].status").value("READY"))
                .andExpect(jsonPath("$[1].id").value(secondId.toString()))
                .andExpect(jsonPath("$[1].lastIndexedAt").doesNotExist());
    }

    @Test
    void getRepositoryReturnsDetailWithStrataPlaceholderAndHandles404And400() throws Exception {
        UUID repoId = UUID.randomUUID();
        Instant now = Instant.parse("2027-01-02T12:00:00Z");

        when(managementService.getRepository(repoId)).thenReturn(new RepositoryDetailResponse(
                repoId, "owner/repo", "Owner", "Repo", "https://github.com/Owner/Repo",
                "main", "abc1234", RepositoryStatus.READY, 10, 20, 0, 0, false, now, now, now, Map.of()
        ));

        mockMvc.perform(get("/api/repositories/{id}", repoId))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.id").value(repoId.toString()))
                .andExpect(jsonPath("$.slug").value("owner/repo"))
                .andExpect(jsonPath("$.strata").isMap());

        UUID missingId = UUID.randomUUID();
        when(managementService.getRepository(missingId))
                .thenThrow(new ApiException(ErrorCode.REPOSITORY_NOT_FOUND, "Repository not found."));
        mockMvc.perform(get("/api/repositories/{id}", missingId))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("REPOSITORY_NOT_FOUND"));

        mockMvc.perform(get("/api/repositories/not-a-uuid"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("VALIDATION_ERROR"));
    }

    @Test
    void deleteRepositoryReturns204AndMaps404And409And502And400() throws Exception {
        UUID repoId = UUID.randomUUID();
        doNothing().when(managementService).deleteRepository(repoId);

        mockMvc.perform(delete("/api/repositories/{id}", repoId))
                .andExpect(status().isNoContent());
        verify(managementService).deleteRepository(repoId);

        UUID missingId = UUID.randomUUID();
        doThrow(new ApiException(ErrorCode.REPOSITORY_NOT_FOUND, "Repository not found."))
                .when(managementService).deleteRepository(missingId);
        mockMvc.perform(delete("/api/repositories/{id}", missingId))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("REPOSITORY_NOT_FOUND"));

        UUID activeId = UUID.randomUUID();
        doThrow(new ApiException(ErrorCode.CONFLICT, "Cannot delete repository while an ingestion job is active."))
                .when(managementService).deleteRepository(activeId);
        mockMvc.perform(delete("/api/repositories/{id}", activeId))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("CONFLICT"));

        UUID failedVectorId = UUID.randomUUID();
        doThrow(new ApiException(ErrorCode.VECTOR_STORE_ERROR, "Failed to remove repository vectors from vector store."))
                .when(managementService).deleteRepository(failedVectorId);
        mockMvc.perform(delete("/api/repositories/{id}", failedVectorId))
                .andExpect(status().isBadGateway())
                .andExpect(jsonPath("$.code").value("VECTOR_STORE_ERROR"));

        mockMvc.perform(delete("/api/repositories/not-a-uuid"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("VALIDATION_ERROR"));
    }
}
