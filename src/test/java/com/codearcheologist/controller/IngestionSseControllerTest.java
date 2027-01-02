package com.codearcheologist.controller;

import com.codearcheologist.dto.RepositorySummary;
import com.codearcheologist.exception.ApiException;
import com.codearcheologist.exception.ErrorCode;
import com.codearcheologist.exception.WebErrorAdvice;
import com.codearcheologist.ingestion.IngestionEventBroadcaster;
import com.codearcheologist.ingestion.IngestionJobOrchestrator;
import com.codearcheologist.model.IngestionJobStatus;
import com.codearcheologist.model.RepositoryStatus;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.time.Instant;
import java.util.UUID;

import static org.hamcrest.Matchers.containsString;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.asyncDispatch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.request;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@WebMvcTest(IngestionJobController.class)
@Import(WebErrorAdvice.class)
@ActiveProfiles("test")
class IngestionSseControllerTest {

    @Autowired
    private MockMvc mockMvc;

    @MockitoBean
    private IngestionJobOrchestrator orchestrator;

    @MockitoBean
    private IngestionEventBroadcaster eventBroadcaster;

    @Test
    void eventsEndpointStreamsSnapshotAndDoneAsTextEventStream() throws Exception {
        UUID jobId = UUID.randomUUID();
        UUID repoId = UUID.randomUUID();
        Instant now = Instant.parse("2027-01-02T12:00:00Z");

        SseEmitter emitter = new SseEmitter(60_000L);
        IngestionEventBroadcaster.JobSnapshotPayload snapshot =
                new IngestionEventBroadcaster.JobSnapshotPayload(
                        jobId, IngestionJobStatus.READY, "DONE", 10, 10, 0, 0, 20, 20, 0, false
                );
        RepositorySummary summary = new RepositorySummary(
                repoId, "owner/repo", "Owner", "Repo", "https://github.com/Owner/Repo",
                "main", "abc1234", RepositoryStatus.READY, 10, 20, 0, 0, false, now, now, now
        );
        emitter.send(SseEmitter.event().name("snapshot").data(snapshot));
        emitter.send(SseEmitter.event().name("done").data(
                IngestionEventBroadcaster.JobDonePayload.from(snapshot, summary)
        ));
        emitter.complete();

        when(eventBroadcaster.subscribe(jobId)).thenReturn(emitter);

        MvcResult mvcResult = mockMvc.perform(get("/api/ingestion-jobs/{jobId}/events", jobId)
                        .accept(MediaType.TEXT_EVENT_STREAM))
                .andExpect(request().asyncStarted())
                .andReturn();

        mockMvc.perform(asyncDispatch(mvcResult))
                .andExpect(status().isOk())
                .andExpect(content().contentTypeCompatibleWith(MediaType.TEXT_EVENT_STREAM))
                .andExpect(content().string(containsString("event:snapshot")))
                .andExpect(content().string(containsString("event:done")))
                .andExpect(content().string(containsString("owner/repo")));
    }

    @Test
    void eventsEndpointReturnsJson404EnvelopeEvenWithSseAcceptHeader() throws Exception {
        UUID missingId = UUID.randomUUID();
        when(eventBroadcaster.subscribe(missingId))
                .thenThrow(new ApiException(ErrorCode.JOB_NOT_FOUND, "Ingestion job not found."));

        mockMvc.perform(get("/api/ingestion-jobs/{jobId}/events", missingId)
                        .accept(MediaType.TEXT_EVENT_STREAM))
                .andExpect(status().isNotFound())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
                .andExpect(jsonPath("$.code").value("JOB_NOT_FOUND"));
    }

    @Test
    void eventsEndpointReturnsJson400EnvelopeForMalformedJobId() throws Exception {
        mockMvc.perform(get("/api/ingestion-jobs/not-a-uuid/events")
                        .accept(MediaType.TEXT_EVENT_STREAM))
                .andExpect(status().isBadRequest())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
                .andExpect(jsonPath("$.code").value("VALIDATION_ERROR"));
    }
}
