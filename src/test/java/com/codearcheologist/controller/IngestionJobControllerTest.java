package com.codearcheologist.controller;

import com.codearcheologist.exception.ApiException;
import com.codearcheologist.exception.ErrorCode;
import com.codearcheologist.exception.WebErrorAdvice;
import com.codearcheologist.ingestion.IngestionEventBroadcaster;
import com.codearcheologist.ingestion.IngestionJobOrchestrator;
import com.codearcheologist.model.IngestionJobStatus;
import com.codearcheologist.model.IngestionWarningCode;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@WebMvcTest(IngestionJobController.class)
@Import(WebErrorAdvice.class)
@ActiveProfiles("test")
class IngestionJobControllerTest {

    @Autowired
    private MockMvc mockMvc;

    @MockitoBean
    private IngestionJobOrchestrator orchestrator;

    @MockitoBean
    private IngestionEventBroadcaster eventBroadcaster;

    @Test
    void getJobReturnsStatusAndWarnings() throws Exception {
        UUID jobId = UUID.randomUUID();
        UUID repoId = UUID.randomUUID();
        Instant now = Instant.parse("2027-01-02T12:00:00Z");

        IngestionJobOrchestrator.IngestionJobDetails details =
                new IngestionJobOrchestrator.IngestionJobDetails(
                        jobId, repoId, "owner/repo", "abc1234",
                        IngestionJobStatus.COMPLETED_WITH_WARNINGS, "DONE", false,
                        10, 8, 2, 0, 20, 20, 3, 1, false, null,
                        now, now, now, now,
                        List.of(new IngestionJobOrchestrator.IngestionWarningSummary(
                                "big.js", IngestionWarningCode.FILE_TOO_LARGE, "Skipped large file.", now
                        ))
                );
        when(orchestrator.getJob(jobId)).thenReturn(details);

        mockMvc.perform(get("/api/ingestion-jobs/{jobId}", jobId))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.jobId").value(jobId.toString()))
                .andExpect(jsonPath("$.repositoryId").value(repoId.toString()))
                .andExpect(jsonPath("$.slug").value("owner/repo"))
                .andExpect(jsonPath("$.status").value("COMPLETED_WITH_WARNINGS"))
                .andExpect(jsonPath("$.warnings[0].code").value("FILE_TOO_LARGE"));
    }

    @Test
    void getJobReturns404EnvelopeWhenMissing() throws Exception {
        UUID jobId = UUID.randomUUID();
        when(orchestrator.getJob(jobId))
                .thenThrow(new ApiException(ErrorCode.JOB_NOT_FOUND, "Ingestion job not found."));

        mockMvc.perform(get("/api/ingestion-jobs/{jobId}", jobId))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("JOB_NOT_FOUND"));
    }

    @Test
    void retryJobReturns202AcceptedWithEnqueuePayload() throws Exception {
        UUID oldJobId = UUID.randomUUID();
        UUID newJobId = UUID.randomUUID();
        UUID repoId = UUID.randomUUID();

        when(orchestrator.retryJob(oldJobId)).thenReturn(
                new IngestionJobOrchestrator.EnqueueResult(
                        newJobId, repoId, "owner/repo", IngestionJobStatus.QUEUED, false
                )
        );

        mockMvc.perform(post("/api/ingestion-jobs/{jobId}/retry", oldJobId))
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.jobId").value(newJobId.toString()))
                .andExpect(jsonPath("$.repositoryId").value(repoId.toString()))
                .andExpect(jsonPath("$.slug").value("owner/repo"))
                .andExpect(jsonPath("$.status").value("QUEUED"))
                .andExpect(jsonPath("$.alreadyRunning").value(false));
    }

    @Test
    void retryJobReturns409ConflictWhenJobIsNotFailed() throws Exception {
        UUID jobId = UUID.randomUUID();
        when(orchestrator.retryJob(jobId))
                .thenThrow(new ApiException(ErrorCode.CONFLICT, "Only failed ingestion jobs can be retried."));

        mockMvc.perform(post("/api/ingestion-jobs/{jobId}/retry", jobId))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("CONFLICT"));
    }

    @Test
    void malformedJobIdReturns400ValidationError() throws Exception {
        mockMvc.perform(get("/api/ingestion-jobs/not-a-uuid"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("VALIDATION_ERROR"));
    }
}
