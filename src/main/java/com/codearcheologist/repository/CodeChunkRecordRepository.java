package com.codearcheologist.repository;

import com.codearcheologist.model.CodeChunkRecord;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.Collection;
import java.util.List;
import java.util.UUID;

public interface CodeChunkRecordRepository
        extends JpaRepository<CodeChunkRecord, UUID> {

    List<CodeChunkRecord> findByRepositoryIdAndFileIdOrderByChunkIndexAsc(UUID repositoryId, UUID fileId);

    List<CodeChunkRecord> findByFileIdIn(Collection<UUID> fileIds);

    List<CodeChunkRecord> findByRepositoryId(UUID repositoryId);

    @Query("select c.vectorId from CodeChunkRecord c where c.repository.id = :repositoryId")
    List<String> findVectorIdsByRepositoryId(@Param("repositoryId") UUID repositoryId);

    long countByRepositoryId(UUID repositoryId);

    void deleteByFileIdIn(Collection<UUID> fileIds);
}
