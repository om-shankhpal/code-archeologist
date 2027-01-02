package com.codearcheologist.vector;

import com.codearcheologist.exception.ApiException;
import com.codearcheologist.exception.ErrorCode;
import com.codearcheologist.support.RepositoryUrlNormalizer;
import io.pinecone.clients.Index;
import io.pinecone.clients.Pinecone;
import io.pinecone.proto.DescribeIndexStatsResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.document.Document;
import org.springframework.ai.vectorstore.SearchRequest;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.ai.vectorstore.filter.Filter;
import org.springframework.ai.vectorstore.filter.FilterExpressionBuilder;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * {@link CodeVectorIndex} adapter backed by Spring AI's {@link VectorStore} / Pinecone integration.
 *
 * <h2>Verified Spring AI {@code 2.0.1} {@code PineconeVectorStore} Behavior</h2>
 * Inspected via {@code javap} against {@code spring-ai-pinecone-store-2.0.1.jar},
 * {@code spring-ai-vector-store-2.0.1.jar}, and {@code pinecone-client-6.2.0.jar}:
 * <ul>
 *   <li><strong>{@code doDelete(List<String>)} (ID-based delete):</strong> Delegates to
 *       {@code pinecone.getIndexConnection(indexName).delete(ids, false, namespace, null)} — a native
 *       Pinecone ID-based delete RPC ({@code deleteAll=false}, {@code filter=null}). This works on
 *       Pinecone Serverless / Starter-tier indexes and does <em>not</em> call the embedding model.</li>
 *   <li><strong>{@code doDelete(Filter.Expression)} (filter-based delete):</strong> Does <em>not</em>
 *       perform a native metadata-filter delete. Instead it runs
 *       {@code similaritySearch(query="", topK=10000, similarityThresholdAll())} to discover IDs and
 *       then calls {@code delete(ids, namespace)}. That consumes an embedding call and silently caps
 *       deletions at 10,000 vectors. Consequently, this adapter <strong>never</strong> uses
 *       filter-based deletes and always deletes exact {@code vector_id}s persisted in PostgreSQL.</li>
 *   <li><strong>Starter-tier / Serverless caveats:</strong> Empty ID lists are skipped before calling
 *       {@code VectorStore.delete(List)} because Pinecone can reject empty delete payloads. Requests
 *       are bounded in batches (default {@value #DEFAULT_DELETE_BATCH_SIZE}, well below Pinecone's
 *       1,000-ID per-request limit). Live verification against a provisioned Pinecone index should still
 *       be run whenever API keys are configured.</li>
 *   <li><strong>Filter expression safety:</strong> {@code PineconeVectorStore.similaritySearch}
 *       converts structured {@link Filter.Expression} nodes with
 *       {@code PineconeFilterExpressionConverter}, which JSON-encodes both keys and values. Paired
 *       with {@link RepositoryUrlNormalizer#validateSlug(String)}, this eliminates raw filter-string
 *       concatenation and quote-injection risks. (Note: Spring AI {@code 2.0.1} converts metadata
 *       filters to protobuf {@code Struct} twice inside {@code similaritySearch}; harmless overhead.)</li>
 *   <li><strong>Read-only health check:</strong> {@code PineconeVectorStore.getNativeClient()} returns
 *       {@code Optional.of(io.pinecone.clients.Pinecone)}, allowing {@link #healthCheck()} to call the
 *       read-only {@code describeIndexStats()} RPC without mutating vectors or calling embeddings.</li>
 * </ul>
 */
@Component
public class PineconeCodeVectorIndex implements CodeVectorIndex {

    public static final int DEFAULT_UPSERT_BATCH_SIZE = 100;
    public static final int DEFAULT_DELETE_BATCH_SIZE = 100;
    public static final int MAX_DELETE_BATCH_SIZE = 1000;
    public static final String METADATA_REPOSITORY_SLUG = "repositorySlug";

    private static final Logger log = LoggerFactory.getLogger(PineconeCodeVectorIndex.class);

    private final ObjectProvider<VectorStore> vectorStoreProvider;
    private final VectorStore directVectorStore;
    private final String indexName;
    private final int upsertBatchSize;
    private final int deleteBatchSize;

    @Autowired
    public PineconeCodeVectorIndex(
            ObjectProvider<VectorStore> vectorStoreProvider,
            @Value("${spring.ai.vectorstore.pinecone.index-name:}") String indexName,
            @Value("${ingestion.upsert-batch-size:" + DEFAULT_UPSERT_BATCH_SIZE + "}") int upsertBatchSize,
            @Value("${ingestion.delete-batch-size:" + DEFAULT_DELETE_BATCH_SIZE + "}") int deleteBatchSize
    ) {
        this.vectorStoreProvider = vectorStoreProvider;
        this.directVectorStore = null;
        this.indexName = normalizeIndexName(indexName);
        this.upsertBatchSize = requirePositive(upsertBatchSize, "upsertBatchSize");
        this.deleteBatchSize = requireInRange(deleteBatchSize, 1, MAX_DELETE_BATCH_SIZE, "deleteBatchSize");
    }

    public PineconeCodeVectorIndex(VectorStore vectorStore, String indexName) {
        this(vectorStore, indexName, DEFAULT_UPSERT_BATCH_SIZE, DEFAULT_DELETE_BATCH_SIZE);
    }

    public PineconeCodeVectorIndex(
            VectorStore vectorStore,
            String indexName,
            int upsertBatchSize,
            int deleteBatchSize
    ) {
        if (vectorStore == null) {
            throw new IllegalArgumentException("vectorStore must not be null");
        }
        this.vectorStoreProvider = null;
        this.directVectorStore = vectorStore;
        this.indexName = normalizeIndexName(indexName);
        this.upsertBatchSize = requirePositive(upsertBatchSize, "upsertBatchSize");
        this.deleteBatchSize = requireInRange(deleteBatchSize, 1, MAX_DELETE_BATCH_SIZE, "deleteBatchSize");
    }

    @Override
    public void upsert(List<VectorChunk> chunks) {
        if (chunks == null || chunks.isEmpty()) {
            return;
        }

        VectorStore vectorStore = requireVectorStore();
        List<Document> documents = new ArrayList<>(chunks.size());

        for (VectorChunk chunk : chunks) {
            if (chunk == null) {
                throw new ApiException(ErrorCode.VALIDATION_ERROR, "Vector chunk must not be null.");
            }
            // Re-validate slug defensively before crossing the vector-store boundary.
            RepositoryUrlNormalizer.validateSlug(chunk.repositorySlug());
            documents.add(new Document(chunk.id(), chunk.content(), chunk.toDocumentMetadata()));
        }

        try {
            for (int i = 0; i < documents.size(); i += upsertBatchSize) {
                int end = Math.min(i + upsertBatchSize, documents.size());
                vectorStore.add(List.copyOf(documents.subList(i, end)));
            }
        } catch (ApiException ex) {
            throw ex;
        } catch (RuntimeException ex) {
            log.error("Pinecone upsert failed for {} chunks", documents.size(), ex);
            throw new ApiException(
                    ErrorCode.VECTOR_STORE_ERROR,
                    "Failed to upsert vectors into vector store.",
                    ex
            );
        }
    }

    @Override
    public void deleteByIds(List<String> vectorIds) {
        if (vectorIds == null || vectorIds.isEmpty()) {
            return;
        }

        LinkedHashSet<String> uniqueIds = new LinkedHashSet<>();
        for (String id : vectorIds) {
            if (id != null && !id.isBlank()) {
                uniqueIds.add(id.trim());
            }
        }

        if (uniqueIds.isEmpty()) {
            return;
        }

        VectorStore vectorStore = requireVectorStore();
        List<String> idList = List.copyOf(uniqueIds);

        try {
            for (int i = 0; i < idList.size(); i += deleteBatchSize) {
                int end = Math.min(i + deleteBatchSize, idList.size());
                vectorStore.delete(List.copyOf(idList.subList(i, end)));
            }
        } catch (ApiException ex) {
            throw ex;
        } catch (RuntimeException ex) {
            log.error("Pinecone deleteByIds failed for {} ids", idList.size(), ex);
            throw new ApiException(
                    ErrorCode.VECTOR_STORE_ERROR,
                    "Failed to delete vectors from vector store.",
                    ex
            );
        }
    }

    @Override
    public List<VectorSearchMatch> search(String query, String repositorySlug, int topK, double minScore) {
        if (query == null || query.isBlank()) {
            throw new ApiException(
                    ErrorCode.VALIDATION_ERROR,
                    "Search query must not be blank.",
                    Map.of("query", "must not be blank")
            );
        }
        if (topK <= 0) {
            throw new ApiException(
                    ErrorCode.VALIDATION_ERROR,
                    "topK must be greater than zero.",
                    Map.of("topK", "must be > 0")
            );
        }
        if (Double.isNaN(minScore) || minScore < 0.0 || minScore > 1.0) {
            throw new ApiException(
                    ErrorCode.VALIDATION_ERROR,
                    "minScore must be between 0.0 and 1.0.",
                    Map.of("minScore", "must be in [0.0, 1.0]")
            );
        }

        SearchRequest.Builder requestBuilder = SearchRequest.builder()
                .query(query)
                .topK(topK)
                .similarityThreshold(minScore);

        if (repositorySlug != null) {
            String validatedSlug = RepositoryUrlNormalizer.validateSlug(repositorySlug);
            Filter.Expression filter = new FilterExpressionBuilder()
                    .eq(METADATA_REPOSITORY_SLUG, validatedSlug)
                    .build();
            requestBuilder.filterExpression(filter);
        }

        VectorStore vectorStore = requireVectorStore();

        try {
            List<Document> results = vectorStore.similaritySearch(requestBuilder.build());
            if (results == null || results.isEmpty()) {
                return List.of();
            }
            return results.stream()
                    .map(this::toSearchMatch)
                    .toList();
        } catch (ApiException ex) {
            throw ex;
        } catch (RuntimeException ex) {
            log.error("Pinecone similaritySearch failed (topK={}, scoped={})",
                    topK, repositorySlug != null, ex);
            throw new ApiException(
                    ErrorCode.VECTOR_STORE_ERROR,
                    "Failed to search vectors in vector store.",
                    ex
            );
        }
    }

    @Override
    public HealthStatus healthCheck() {
        VectorStore vectorStore = resolveVectorStore();
        if (vectorStore == null) {
            return new HealthStatus(false, indexName, null, "VectorStore is not configured.");
        }

        try {
            Optional<Object> nativeClient = vectorStore.getNativeClient();
            if (nativeClient.isPresent() && nativeClient.get() instanceof Pinecone pinecone && indexName != null) {
                Index index = pinecone.getIndexConnection(indexName);
                DescribeIndexStatsResponse stats = index.describeIndexStats();
                long totalVectors = stats != null ? stats.getTotalVectorCount() : 0L;
                return new HealthStatus(true, indexName, totalVectors, "OK");
            }
            return new HealthStatus(
                    true,
                    indexName,
                    null,
                    "VectorStore available (native index stats unavailable)."
            );
        } catch (RuntimeException ex) {
            log.warn("Pinecone health check failed: {}", ex.getClass().getSimpleName());
            return new HealthStatus(
                    false,
                    indexName,
                    null,
                    "Vector store health check failed: " + ex.getClass().getSimpleName()
            );
        }
    }

    private VectorStore resolveVectorStore() {
        if (directVectorStore != null) {
            return directVectorStore;
        }
        return vectorStoreProvider != null ? vectorStoreProvider.getIfAvailable() : null;
    }

    private VectorStore requireVectorStore() {
        VectorStore vectorStore = resolveVectorStore();
        if (vectorStore == null) {
            throw new ApiException(
                    ErrorCode.VECTOR_STORE_ERROR,
                    "Vector store is not configured."
            );
        }
        return vectorStore;
    }

    private VectorSearchMatch toSearchMatch(Document document) {
        Map<String, Object> metadata = document.getMetadata() != null ? document.getMetadata() : Map.of();
        double score = document.getScore() != null ? document.getScore() : 0.0;
        return new VectorSearchMatch(
                document.getId(),
                document.getText(),
                score,
                asString(metadata.get(METADATA_REPOSITORY_SLUG)),
                asString(metadata.get("filePath")),
                asInteger(metadata.get("startLine")),
                asInteger(metadata.get("endLine")),
                asString(metadata.get("symbolName")),
                asString(metadata.get("symbolKind")),
                asString(metadata.get("language")),
                asBoolean(metadata.get("isTest")),
                metadata
        );
    }

    private static String normalizeIndexName(String value) {
        return value == null || value.isBlank() ? null : value.trim();
    }

    private static int requirePositive(int value, String name) {
        if (value <= 0) {
            throw new IllegalArgumentException(name + " must be > 0");
        }
        return value;
    }

    private static int requireInRange(int value, int min, int max, String name) {
        if (value < min || value > max) {
            throw new IllegalArgumentException(name + " must be between " + min + " and " + max);
        }
        return value;
    }

    private static String asString(Object value) {
        return value == null ? null : String.valueOf(value);
    }

    private static Integer asInteger(Object value) {
        if (value instanceof Number number) {
            return number.intValue();
        }
        if (value instanceof String str && !str.isBlank()) {
            try {
                return Integer.parseInt(str.trim());
            } catch (NumberFormatException ignored) {
                return null;
            }
        }
        return null;
    }

    private static boolean asBoolean(Object value) {
        if (value instanceof Boolean bool) {
            return bool;
        }
        if (value instanceof String str) {
            return Boolean.parseBoolean(str.trim());
        }
        return false;
    }
}
