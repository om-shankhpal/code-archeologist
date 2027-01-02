package com.codearcheologist.vector;

import java.util.List;

/**
 * Port isolating vector storage operations from application services.
 *
 * <p>PostgreSQL remains the canonical source of truth for repository metadata, file snapshots,
 * and vector IDs; this port handles only embedding upsert, ID-based deletion, semantic search,
 * and read-only health verification.</p>
 */
public interface CodeVectorIndex {

    /**
     * Upserts the supplied chunks in bounded batches. Empty lists are ignored safely.
     */
    void upsert(List<VectorChunk> chunks);

    /**
     * Deletes vectors by their exact IDs in bounded batches. Empty lists are ignored safely.
     */
    void deleteByIds(List<String> vectorIds);

    /**
     * Runs semantic similarity search.
     *
     * @param query          natural-language or code search query
     * @param repositorySlug canonical {@code owner/repo} slug to filter by, or {@code null} for cross-repo search
     * @param topK           maximum number of results to return (must be &gt; 0)
     * @param minScore       minimum similarity score in {@code [0.0, 1.0]}
     * @return matching chunks ordered as returned by the underlying vector store
     */
    List<VectorSearchMatch> search(String query, String repositorySlug, int topK, double minScore);

    /**
     * Performs a strictly read-only health check against the underlying vector store.
     * Must never write test vectors or consume embedding tokens.
     */
    HealthStatus healthCheck();

    /**
     * Read-only health snapshot for a {@link CodeVectorIndex} adapter.
     */
    record HealthStatus(
            boolean healthy,
            String indexName,
            Long totalVectorCount,
            String message
    ) {
    }
}
