package com.codearcheologist.controller;

import com.codearcheologist.dto.IngestRepositoryRequest;
import com.codearcheologist.ingestion.IngestionJobOrchestrator;
import jakarta.validation.Valid;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/repositories")
public class RepositoryController {

    private final IngestionJobOrchestrator orchestrator;

    public RepositoryController(IngestionJobOrchestrator orchestrator) {
        this.orchestrator = orchestrator;
    }

    @PostMapping("/ingest")
    public ResponseEntity<IngestionJobOrchestrator.EnqueueResult> ingestRepository(
            @Valid @RequestBody IngestRepositoryRequest request
    ) {
        IngestionJobOrchestrator.EnqueueResult result = orchestrator.enqueueIngestion(
                request.repositoryUrl(),
                request.forceReindexOrDefault()
        );
        return ResponseEntity.status(HttpStatus.ACCEPTED).body(result);
    }
}
