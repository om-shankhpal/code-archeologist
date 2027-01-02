package com.codearcheologist.model;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.FetchType;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.JoinColumn;
import jakarta.persistence.ManyToOne;
import jakarta.persistence.PrePersist;
import jakarta.persistence.PreUpdate;
import jakarta.persistence.Table;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

import java.time.Instant;
import java.util.UUID;

/**
 * Persisted source snapshot for an indexed repository file.
 * The PostgreSQL-generated {@code search_vector} column is intentionally unmapped
 * so Hibernate never attempts to bind or validate it as text.
 */
@Entity
@Table(name = "repository_files")
public class RepositoryFileSnapshot {

    @Id
    @GeneratedValue(strategy = GenerationType.UUID)
    private UUID id;

    @ManyToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "repository_id", nullable = false)
    private IndexedRepository repository;

    @Column(name = "path", nullable = false, length = 1000)
    private String path;

    @Column(name = "language", nullable = false, length = 40)
    private String language;

    @Column(name = "stratum", nullable = false, length = 64)
    private String stratum;

    @JdbcTypeCode(SqlTypes.CHAR)
    @Column(name = "content_hash", nullable = false, length = 64, columnDefinition = "CHAR(64)")
    private String contentHash;

    @Column(name = "line_count", nullable = false)
    private int lineCount;

    @Column(name = "size_bytes", nullable = false)
    private int sizeBytes;

    @Column(name = "is_test", nullable = false)
    private boolean test;

    @Column(name = "content", nullable = false, columnDefinition = "TEXT")
    private String content;

    @Column(name = "commit_sha", nullable = false, length = 64)
    private String commitSha;

    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;

    public RepositoryFileSnapshot() {
    }

    public RepositoryFileSnapshot(
            IndexedRepository repository,
            String path,
            String language,
            String stratum,
            String contentHash,
            int lineCount,
            int sizeBytes,
            boolean test,
            String content,
            String commitSha
    ) {
        this.repository = repository;
        this.path = path;
        this.language = language;
        this.stratum = stratum;
        this.contentHash = contentHash;
        this.lineCount = lineCount;
        this.sizeBytes = sizeBytes;
        this.test = test;
        this.content = content;
        this.commitSha = commitSha;
    }

    @PrePersist
    protected void onCreate() {
        if (updatedAt == null) {
            updatedAt = Instant.now();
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

    public String getPath() {
        return path;
    }

    public void setPath(String path) {
        this.path = path;
    }

    public String getLanguage() {
        return language;
    }

    public void setLanguage(String language) {
        this.language = language;
    }

    public String getStratum() {
        return stratum;
    }

    public void setStratum(String stratum) {
        this.stratum = stratum;
    }

    public String getContentHash() {
        return contentHash;
    }

    public void setContentHash(String contentHash) {
        this.contentHash = contentHash;
    }

    public int getLineCount() {
        return lineCount;
    }

    public void setLineCount(int lineCount) {
        this.lineCount = lineCount;
    }

    public int getSizeBytes() {
        return sizeBytes;
    }

    public void setSizeBytes(int sizeBytes) {
        this.sizeBytes = sizeBytes;
    }

    public boolean isTest() {
        return test;
    }

    public void setTest(boolean test) {
        this.test = test;
    }

    public String getContent() {
        return content;
    }

    public void setContent(String content) {
        this.content = content;
    }

    public String getCommitSha() {
        return commitSha;
    }

    public void setCommitSha(String commitSha) {
        this.commitSha = commitSha;
    }

    public Instant getUpdatedAt() {
        return updatedAt;
    }
}
