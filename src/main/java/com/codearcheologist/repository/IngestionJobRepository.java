package com.codearcheologist.repository;

import com.codearcheologist.model.IngestionJob;
import com.codearcheologist.model.IngestionJobStatus;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface IngestionJobRepository
        extends JpaRepository<IngestionJob, UUID> {

    Optional<IngestionJob> findFirstByRepositoryIdAndStatusInOrderByCreatedAtDesc(
            UUID repositoryId,
            Collection<IngestionJobStatus> statuses
    );

    Optional<IngestionJob> findFirstByRepositoryIdAndStatusInOrderByFinishedAtDesc(
            UUID repositoryId,
            Collection<IngestionJobStatus> statuses
    );

    Optional<IngestionJob> findFirstByRepositoryIdAndStatusNotInOrderByFinishedAtDesc(
            UUID repositoryId,
            Collection<IngestionJobStatus> statuses
    );

    List<IngestionJob> findByStatusIn(Collection<IngestionJobStatus> statuses);

    List<IngestionJob> findByRepositoryIdOrderByCreatedAtDesc(UUID repositoryId);
}
