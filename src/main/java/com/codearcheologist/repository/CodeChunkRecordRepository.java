package com.codearcheologist.repository;

import com.codearcheologist.model.CodeChunkRecord;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.Collection;
import java.util.List;
import java.util.UUID;

public interface CodeChunkRecordRepository
        extends JpaRepository<CodeChunkRecord, UUID> {

    List<CodeChunkRecord> findByRepositoryIdAndFileIdOrderByChunkIndexAsc(UUID repositoryId, UUID fileId);

    List<CodeChunkRecord> findByFileIdIn(Collection<UUID> fileIds);

    List<CodeChunkRecord> findByRepositoryId(UUID repositoryId);

    long countByRepositoryId(UUID repositoryId);

    void deleteByFileIdIn(Collection<UUID> fileIds);
}
