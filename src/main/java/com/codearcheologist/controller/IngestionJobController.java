package com.codearcheologist.controller;

import com.codearcheologist.ingestion.IngestionEventBroadcaster;
import com.codearcheologist.ingestion.IngestionJobOrchestrator;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.util.UUID;

@RestController
@RequestMapping("/api/ingestion-jobs")
public class IngestionJobController {

    private final IngestionJobOrchestrator orchestrator;
    private final IngestionEventBroadcaster eventBroadcaster;

    public IngestionJobController(
            IngestionJobOrchestrator orchestrator,
            IngestionEventBroadcaster eventBroadcaster
    ) {
        this.orchestrator = orchestrator;
        this.eventBroadcaster = eventBroadcaster;
    }

    @GetMapping("/{jobId}")
    public IngestionJobOrchestrator.IngestionJobDetails getJob(@PathVariable UUID jobId) {
        return orchestrator.getJob(jobId);
    }

    @GetMapping(value = "/{jobId}/events", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter streamJobEvents(@PathVariable UUID jobId) {
        return eventBroadcaster.subscribe(jobId);
    }

    @PostMapping("/{jobId}/retry")
    public ResponseEntity<IngestionJobOrchestrator.EnqueueResult> retryJob(@PathVariable UUID jobId) {
        IngestionJobOrchestrator.EnqueueResult result = orchestrator.retryJob(jobId);
        return ResponseEntity.status(HttpStatus.ACCEPTED).body(result);
    }
}
