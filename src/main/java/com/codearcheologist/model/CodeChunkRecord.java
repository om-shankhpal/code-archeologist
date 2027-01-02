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
import jakarta.persistence.Table;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

import java.time.Instant;
import java.util.UUID;

/**
 * Metadata and Pinecone vector-ID registry for an indexed code chunk.
 * The trigger-maintained {@code search_vector} column is intentionally unmapped
 * so Hibernate never attempts to bind or validate it as text.
 */
@Entity
@Table(name = "code_chunks")
public class CodeChunkRecord {

    @Id
    @GeneratedValue(strategy = GenerationType.UUID)
    private UUID id;

    @ManyToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "repository_id", nullable = false)
    private IndexedRepository repository;

    @ManyToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "file_id", nullable = false)
    private RepositoryFileSnapshot file;

    @Column(name = "vector_id", nullable = false, unique = true, length = 128)
    private String vectorId;

    @Column(name = "chunk_index", nullable = false)
    private int chunkIndex;

    @Column(name = "symbol_name", length = 255)
    private String symbolName;

    @Enumerated(EnumType.STRING)
    @Column(name = "symbol_kind", length = 40)
    private SymbolKind symbolKind;

    @Column(name = "language", nullable = false, length = 40)
    private String language;

    @Column(name = "start_line", nullable = false)
    private int startLine;

    @Column(name = "end_line", nullable = false)
    private int endLine;

    @JdbcTypeCode(SqlTypes.CHAR)
    @Column(name = "content_hash", nullable = false, length = 64, columnDefinition = "CHAR(64)")
    private String contentHash;

    @Column(name = "is_test", nullable = false)
    private boolean test;

    @Column(name = "token_estimate", nullable = false)
    private int tokenEstimate;

    @Column(name = "content", nullable = false, columnDefinition = "TEXT")
    private String content;

    @Column(name = "created_at", nullable = false)
    private Instant createdAt;

    public CodeChunkRecord() {
    }

    public CodeChunkRecord(
            IndexedRepository repository,
            RepositoryFileSnapshot file,
            String vectorId,
            int chunkIndex,
            String symbolName,
            SymbolKind symbolKind,
            String language,
            int startLine,
            int endLine,
            String contentHash,
            boolean test,
            int tokenEstimate,
            String content
    ) {
        this.repository = repository;
        this.file = file;
        this.vectorId = vectorId;
        this.chunkIndex = chunkIndex;
        this.symbolName = symbolName;
        this.symbolKind = symbolKind;
        this.language = language;
        this.startLine = startLine;
        this.endLine = endLine;
        this.contentHash = contentHash;
        this.test = test;
        this.tokenEstimate = tokenEstimate;
        this.content = content;
    }

    @PrePersist
    protected void onCreate() {
        if (createdAt == null) {
            createdAt = Instant.now();
        }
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

    public RepositoryFileSnapshot getFile() {
        return file;
    }

    public void setFile(RepositoryFileSnapshot file) {
        this.file = file;
    }

    public String getVectorId() {
        return vectorId;
    }

    public void setVectorId(String vectorId) {
        this.vectorId = vectorId;
    }

    public int getChunkIndex() {
        return chunkIndex;
    }

    public void setChunkIndex(int chunkIndex) {
        this.chunkIndex = chunkIndex;
    }

    public String getSymbolName() {
        return symbolName;
    }

    public void setSymbolName(String symbolName) {
        this.symbolName = symbolName;
    }

    public SymbolKind getSymbolKind() {
        return symbolKind;
    }

    public void setSymbolKind(SymbolKind symbolKind) {
        this.symbolKind = symbolKind;
    }

    public String getLanguage() {
        return language;
    }

    public void setLanguage(String language) {
        this.language = language;
    }

    public int getStartLine() {
        return startLine;
    }

    public void setStartLine(int startLine) {
        this.startLine = startLine;
    }

    public int getEndLine() {
        return endLine;
    }

    public void setEndLine(int endLine) {
        this.endLine = endLine;
    }

    public String getContentHash() {
        return contentHash;
    }

    public void setContentHash(String contentHash) {
        this.contentHash = contentHash;
    }

    public boolean isTest() {
        return test;
    }

    public void setTest(boolean test) {
        this.test = test;
    }

    public int getTokenEstimate() {
        return tokenEstimate;
    }

    public void setTokenEstimate(int tokenEstimate) {
        this.tokenEstimate = tokenEstimate;
    }

    public String getContent() {
        return content;
    }

    public void setContent(String content) {
        this.content = content;
    }

    public Instant getCreatedAt() {
        return createdAt;
    }
}
