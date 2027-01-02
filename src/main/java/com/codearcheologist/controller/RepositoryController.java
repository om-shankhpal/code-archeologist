package com.codearcheologist.controller;

import com.codearcheologist.dto.IngestRepositoryRequest;
import com.codearcheologist.dto.RepositoryDetailResponse;
import com.codearcheologist.dto.RepositorySummary;
import com.codearcheologist.ingestion.IngestionJobOrchestrator;
import com.codearcheologist.service.RepositoryManagementService;
import jakarta.validation.Valid;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.UUID;

@RestController
@RequestMapping("/api/repositories")
public class RepositoryController {

    private final IngestionJobOrchestrator orchestrator;
    private final RepositoryManagementService managementService;

    public RepositoryController(
            IngestionJobOrchestrator orchestrator,
            RepositoryManagementService managementService
    ) {
        this.orchestrator = orchestrator;
        this.managementService = managementService;
    }

    @GetMapping
    public List<RepositorySummary> listRepositories() {
        return managementService.listRepositories();
    }

    @GetMapping("/{id}")
    public RepositoryDetailResponse getRepository(@PathVariable UUID id) {
        return managementService.getRepository(id);
    }

    @DeleteMapping("/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void deleteRepository(@PathVariable UUID id) {
        managementService.deleteRepository(id);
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
