package com.codearcheologist.repository;

import com.codearcheologist.model.RepositoryFileSnapshot;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface RepositoryFileSnapshotRepository
        extends JpaRepository<RepositoryFileSnapshot, UUID> {

    Optional<RepositoryFileSnapshot> findByRepositoryIdAndPath(UUID repositoryId, String path);

    List<RepositoryFileSnapshot> findByRepositoryIdOrderByPathAsc(UUID repositoryId);

    List<RepositoryFileSnapshot> findByRepositoryIdAndStratumOrderByPathAsc(UUID repositoryId, String stratum);

    long countByRepositoryId(UUID repositoryId);
}
