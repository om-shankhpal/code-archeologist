package com.codearcheologist.controller;

import com.codearcheologist.ingestion.IngestionJobOrchestrator;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.UUID;

@RestController
@RequestMapping("/api/ingestion-jobs")
public class IngestionJobController {

    private final IngestionJobOrchestrator orchestrator;

    public IngestionJobController(IngestionJobOrchestrator orchestrator) {
        this.orchestrator = orchestrator;
    }

    @GetMapping("/{jobId}")
    public IngestionJobOrchestrator.IngestionJobDetails getJob(@PathVariable UUID jobId) {
        return orchestrator.getJob(jobId);
    }

    @PostMapping("/{jobId}/retry")
    public ResponseEntity<IngestionJobOrchestrator.EnqueueResult> retryJob(@PathVariable UUID jobId) {
        IngestionJobOrchestrator.EnqueueResult result = orchestrator.retryJob(jobId);
        return ResponseEntity.status(HttpStatus.ACCEPTED).body(result);
    }
}
