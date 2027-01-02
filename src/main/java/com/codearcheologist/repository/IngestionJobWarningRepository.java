package com.codearcheologist.repository;

import com.codearcheologist.model.IngestionJobWarning;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;
import java.util.UUID;

public interface IngestionJobWarningRepository
        extends JpaRepository<IngestionJobWarning, UUID> {

    List<IngestionJobWarning> findByJobIdOrderByCreatedAtAsc(UUID jobId);
}
