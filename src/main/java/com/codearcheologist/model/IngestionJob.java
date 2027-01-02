package com.codearcheologist.model;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.FetchType;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.JoinColumn;
import jakarta.persistence.ManyToOne;
import jakarta.persistence.PrePersist;
import jakarta.persistence.PreUpdate;
import jakarta.persistence.Table;

import java.time.Instant;
import java.util.UUID;

@Entity
@Table(name = "ingestion_jobs")
public class IngestionJob {

    @Id
    @GeneratedValue(strategy = GenerationType.UUID)
    private UUID id;

    @ManyToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "repository_id", nullable = false)
    private IndexedRepository repository;

    @Column(name = "target_commit_sha", length = 64)
    private String targetCommitSha;

    @Enumerated(EnumType.STRING)
    @Column(name = "status", nullable = false, length = 32)
    private IngestionJobStatus status = IngestionJobStatus.QUEUED;

    @Column(name = "phase", nullable = false, length = 48)
    private String phase = "WAITING";

    @Column(name = "force_reindex", nullable = false)
    private boolean forceReindex;

    @Column(name = "files_discovered", nullable = false)
    private int filesDiscovered;

    @Column(name = "files_processed", nullable = false)
    private int filesProcessed;

    @Column(name = "files_skipped", nullable = false)
    private int filesSkipped;

    @Column(name = "files_unchanged", nullable = false)
    private int filesUnchanged;

    @Column(name = "chunks_total", nullable = false)
    private int chunksTotal;

    @Column(name = "chunks_indexed", nullable = false)
    private int chunksIndexed;

    @Column(name = "vectors_deleted", nullable = false)
    private int vectorsDeleted;

    @Column(name = "warning_count", nullable = false)
    private int warningCount;

    @Column(name = "is_truncated", nullable = false)
    private boolean truncated;

    @Column(name = "error_message", columnDefinition = "TEXT")
    private String errorMessage;

    @Column(name = "started_at")
    private Instant startedAt;

    @Column(name = "finished_at")
    private Instant finishedAt;

    @Column(name = "created_at", nullable = false)
    private Instant createdAt;

    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;

    public IngestionJob() {
    }

    public IngestionJob(IndexedRepository repository, boolean forceReindex) {
        this.repository = repository;
        this.forceReindex = forceReindex;
    }

    @PrePersist
    protected void onCreate() {
        Instant now = Instant.now();
        if (createdAt == null) {
            createdAt = now;
        }
        if (updatedAt == null) {
            updatedAt = now;
        }
    }

    @PreUpdate
    protected void onUpdate() {
        updatedAt = Instant.now();
    }

    public UUID getId() {
        return id;
    }

    public IndexedRepository getRepository() {
        return repository;
    }

    public void setRepository(IndexedRepository repository) {
        this.repository = repository;
    }

    public String getTargetCommitSha() {
        return targetCommitSha;
    }

    public void setTargetCommitSha(String targetCommitSha) {
        this.targetCommitSha = targetCommitSha;
    }

    public IngestionJobStatus getStatus() {
        return status;
    }

    public void setStatus(IngestionJobStatus status) {
        this.status = status;
    }

    public String getPhase() {
        return phase;
    }

    public void setPhase(String phase) {
        this.phase = phase;
    }

    public boolean isForceReindex() {
        return forceReindex;
    }

    public void setForceReindex(boolean forceReindex) {
        this.forceReindex = forceReindex;
    }

    public int getFilesDiscovered() {
        return filesDiscovered;
    }

    public void setFilesDiscovered(int filesDiscovered) {
        this.filesDiscovered = filesDiscovered;
    }

    public int getFilesProcessed() {
        return filesProcessed;
    }

    public void setFilesProcessed(int filesProcessed) {
        this.filesProcessed = filesProcessed;
    }

    public int getFilesSkipped() {
        return filesSkipped;
    }

    public void setFilesSkipped(int filesSkipped) {
        this.filesSkipped = filesSkipped;
    }

    public int getFilesUnchanged() {
        return filesUnchanged;
    }

    public void setFilesUnchanged(int filesUnchanged) {
        this.filesUnchanged = filesUnchanged;
    }

    public int getChunksTotal() {
        return chunksTotal;
    }

    public void setChunksTotal(int chunksTotal) {
        this.chunksTotal = chunksTotal;
    }

    public int getChunksIndexed() {
        return chunksIndexed;
    }

    public void setChunksIndexed(int chunksIndexed) {
        this.chunksIndexed = chunksIndexed;
    }

    public int getVectorsDeleted() {
        return vectorsDeleted;
    }

    public void setVectorsDeleted(int vectorsDeleted) {
        this.vectorsDeleted = vectorsDeleted;
    }

    public int getWarningCount() {
        return warningCount;
    }

    public void setWarningCount(int warningCount) {
        this.warningCount = warningCount;
    }

    public boolean isTruncated() {
        return truncated;
    }

    public void setTruncated(boolean truncated) {
        this.truncated = truncated;
    }

    public String getErrorMessage() {
        return errorMessage;
    }

    public void setErrorMessage(String errorMessage) {
        this.errorMessage = errorMessage;
    }

    public Instant getStartedAt() {
        return startedAt;
    }

    public void setStartedAt(Instant startedAt) {
        this.startedAt = startedAt;
    }

    public Instant getFinishedAt() {
        return finishedAt;
    }

    public void setFinishedAt(Instant finishedAt) {
        this.finishedAt = finishedAt;
    }

    public Instant getCreatedAt() {
        return createdAt;
    }

    public Instant getUpdatedAt() {
        return updatedAt;
    }
}
