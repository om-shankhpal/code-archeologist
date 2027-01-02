package com.codearcheologist.vector;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * A similarity-search result returned by {@link CodeVectorIndex#search}.
 */
public record VectorSearchMatch(
        String id,
        String content,
        double score,
        String repositorySlug,
        String filePath,
        Integer startLine,
        Integer endLine,
        String symbolName,
        String symbolKind,
        String language,
        boolean isTest,
        Map<String, Object> metadata
) {

    public VectorSearchMatch {
        metadata = metadata == null || metadata.isEmpty()
                ? Map.of()
                : Collections.unmodifiableMap(new LinkedHashMap<>(metadata));
    }
}
