package com.codearcheologist.vector;

import com.codearcheologist.support.RepositoryUrlNormalizer;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

/**
 * A single code chunk prepared for upsert into a {@link CodeVectorIndex}.
 */
public record VectorChunk(
        String id,
        String content,
        String repositorySlug,
        String filePath,
        int chunkIndex,
        String language,
        String symbolName,
        String symbolKind,
        Integer startLine,
        Integer endLine,
        boolean isTest,
        Map<String, Object> metadata
) {

    private static final Set<String> CORE_METADATA_KEYS = Set.of(
            "repositorySlug",
            "filePath",
            "chunkIndex",
            "isTest",
            "language",
            "symbolName",
            "symbolKind",
            "startLine",
            "endLine"
    );

    public VectorChunk {
        if (id == null || id.isBlank()) {
            throw new IllegalArgumentException("VectorChunk id must not be blank.");
        }
        if (content == null || content.isBlank()) {
            throw new IllegalArgumentException("VectorChunk content must not be blank.");
        }
        repositorySlug = RepositoryUrlNormalizer.validateSlug(repositorySlug);
        if (filePath == null || filePath.isBlank()) {
            throw new IllegalArgumentException("VectorChunk filePath must not be blank.");
        }
        if (chunkIndex < 0) {
            throw new IllegalArgumentException("VectorChunk chunkIndex must not be negative.");
        }
        if (startLine != null && startLine < 1) {
            throw new IllegalArgumentException("VectorChunk startLine must be >= 1.");
        }
        if (endLine != null && endLine < 1) {
            throw new IllegalArgumentException("VectorChunk endLine must be >= 1.");
        }
        if (endLine != null && startLine != null && endLine < startLine) {
            throw new IllegalArgumentException("VectorChunk endLine must be >= startLine.");
        }
        metadata = metadata == null || metadata.isEmpty()
                ? Map.of()
                : Collections.unmodifiableMap(new LinkedHashMap<>(metadata));
    }

    /**
     * Convenience constructor with no extra metadata map.
     */
    public VectorChunk(
            String id,
            String content,
            String repositorySlug,
            String filePath,
            int chunkIndex,
            String language,
            String symbolName,
            String symbolKind,
            Integer startLine,
            Integer endLine,
            boolean isTest
    ) {
        this(id, content, repositorySlug, filePath, chunkIndex, language, symbolName, symbolKind,
                startLine, endLine, isTest, Map.of());
    }

    /**
     * Builds the canonical metadata map persisted alongside the vector embedding.
     * Core identity keys cannot be overridden by extra entries in {@link #metadata()}.
     */
    public Map<String, Object> toDocumentMetadata() {
        Map<String, Object> combined = new LinkedHashMap<>();
        metadata.forEach((key, value) -> {
            if (key != null && !key.isBlank() && value != null && !CORE_METADATA_KEYS.contains(key)) {
                combined.put(key, value);
            }
        });
        combined.put("repositorySlug", repositorySlug);
        combined.put("filePath", filePath);
        combined.put("chunkIndex", chunkIndex);
        combined.put("isTest", isTest);
        if (language != null && !language.isBlank()) {
            combined.put("language", language);
        }
        if (symbolName != null && !symbolName.isBlank()) {
            combined.put("symbolName", symbolName);
        }
        if (symbolKind != null && !symbolKind.isBlank()) {
            combined.put("symbolKind", symbolKind);
        }
        if (startLine != null) {
            combined.put("startLine", startLine);
        }
        if (endLine != null) {
            combined.put("endLine", endLine);
        }
        return combined;
    }
}
