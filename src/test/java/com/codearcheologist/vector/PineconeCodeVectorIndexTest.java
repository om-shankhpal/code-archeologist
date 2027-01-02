package com.codearcheologist.vector;

import com.codearcheologist.exception.ApiException;
import com.codearcheologist.exception.ErrorCode;
import com.codearcheologist.vector.CodeVectorIndex.HealthStatus;
import io.pinecone.clients.Index;
import io.pinecone.clients.Pinecone;
import io.pinecone.proto.DescribeIndexStatsResponse;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Captor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.ai.document.Document;
import org.springframework.ai.vectorstore.SearchRequest;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.ai.vectorstore.filter.converter.PineconeFilterExpressionConverter;
import org.springframework.beans.factory.ObjectProvider;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class PineconeCodeVectorIndexTest {

    @Mock
    private VectorStore vectorStore;

    @Captor
    private ArgumentCaptor<List<Document>> documentsCaptor;

    @Captor
    private ArgumentCaptor<List<String>> idsCaptor;

    @Captor
    private ArgumentCaptor<SearchRequest> searchRequestCaptor;

    private PineconeCodeVectorIndex index;

    @BeforeEach
    void setUp() {
        index = new PineconeCodeVectorIndex(vectorStore, "code-archeologist-vectors", 2, 2);
    }

    @Test
    void upsertIgnoresNullAndEmptyLists() {
        index.upsert(null);
        index.upsert(List.of());

        verifyNoInteractions(vectorStore);
    }

    @Test
    void upsertBatchesChunksAndPreservesCanonicalMetadata() {
        Map<String, Object> extraMetadata = new LinkedHashMap<>();
        extraMetadata.put("repositorySlug", "spoofed/other");
        extraMetadata.put("commitSha", "abc123");
        extraMetadata.put("nullableExtra", null);

        VectorChunk c1 = new VectorChunk(
                "id-1", "class A {}", "Owner/Repo", "src/A.java", 0,
                "java", "A", "CLASS", 1, 10, false, extraMetadata
        );
        VectorChunk c2 = new VectorChunk(
                "id-2", "class B {}", "owner/repo", "src/test/BTest.java", 1,
                "java", "BTest", "CLASS", 1, 20, true
        );
        VectorChunk c3 = new VectorChunk(
                "id-3", "export const x = 1;", "owner/repo", "src/x.ts", 0,
                "typescript", null, null, null, null, false
        );

        index.upsert(List.of(c1, c2, c3));

        verify(vectorStore, times(2)).add(documentsCaptor.capture());
        List<List<Document>> batches = documentsCaptor.getAllValues();
        assertThat(batches.get(0)).hasSize(2);
        assertThat(batches.get(1)).hasSize(1);

        Document first = batches.get(0).get(0);
        assertThat(first.getId()).isEqualTo("id-1");
        assertThat(first.getText()).isEqualTo("class A {}");
        assertThat(first.getMetadata())
                .containsEntry("repositorySlug", "owner/repo")
                .containsEntry("filePath", "src/A.java")
                .containsEntry("chunkIndex", 0)
                .containsEntry("isTest", false)
                .containsEntry("language", "java")
                .containsEntry("symbolName", "A")
                .containsEntry("symbolKind", "CLASS")
                .containsEntry("startLine", 1)
                .containsEntry("endLine", 10)
                .containsEntry("commitSha", "abc123")
                .doesNotContainKey("nullableExtra");
    }

    @Test
    void upsertWrapsVectorStoreFailureAsVectorStoreError() {
        VectorChunk chunk = new VectorChunk(
                "id-1", "class A {}", "owner/repo", "src/A.java", 0,
                "java", "A", "CLASS", 1, 3, false
        );
        doThrow(new RuntimeException("pinecone unavailable")).when(vectorStore).add(anyList());

        assertThatThrownBy(() -> index.upsert(List.of(chunk)))
                .isInstanceOf(ApiException.class)
                .extracting(ex -> ((ApiException) ex).getErrorCode())
                .isEqualTo(ErrorCode.VECTOR_STORE_ERROR);
    }

    @Test
    void deleteByIdsIgnoresEmptyNullAndBlankLists() {
        index.deleteByIds(null);
        index.deleteByIds(List.of());
        index.deleteByIds(Arrays.asList(null, "", "   "));

        verifyNoInteractions(vectorStore);
    }

    @Test
    void deleteByIdsDeduplicatesTrimsAndBatchesCalls() {
        List<String> ids = Arrays.asList(" v1 ", "v2", "v1", null, "  ", "v3", "v4", "v5");

        index.deleteByIds(ids);

        verify(vectorStore, times(3)).delete(idsCaptor.capture());
        assertThat(idsCaptor.getAllValues()).containsExactly(
                List.of("v1", "v2"),
                List.of("v3", "v4"),
                List.of("v5")
        );
    }

    @Test
    void deleteByIdsWrapsVectorStoreFailureAsVectorStoreError() {
        doThrow(new RuntimeException("timeout")).when(vectorStore).delete(anyList());

        assertThatThrownBy(() -> index.deleteByIds(List.of("v1")))
                .isInstanceOf(ApiException.class)
                .extracting(ex -> ((ApiException) ex).getErrorCode())
                .isEqualTo(ErrorCode.VECTOR_STORE_ERROR);
    }

    @Test
    void searchWithSlugBuildsStructuredFilterAndMapsMatches() {
        Document doc = Document.builder()
                .id("chunk-1")
                .text("public void handle() {}")
                .score(0.87)
                .metadata(Map.of(
                        "repositorySlug", "owner/repo",
                        "filePath", "src/Handler.java",
                        "startLine", 12L,
                        "endLine", 25.0,
                        "symbolName", "handle",
                        "symbolKind", "METHOD",
                        "language", "java",
                        "isTest", Boolean.TRUE
                ))
                .build();

        when(vectorStore.similaritySearch(any(SearchRequest.class))).thenReturn(List.of(doc));

        List<VectorSearchMatch> matches = index.search("handle request", "Owner/Repo", 12, 0.35);

        verify(vectorStore).similaritySearch(searchRequestCaptor.capture());
        SearchRequest captured = searchRequestCaptor.getValue();
        assertThat(captured.getQuery()).isEqualTo("handle request");
        assertThat(captured.getTopK()).isEqualTo(12);
        assertThat(captured.getSimilarityThreshold()).isEqualTo(0.35);
        assertThat(captured.getFilterExpression()).isNotNull();

        String pineconeFilter = new PineconeFilterExpressionConverter()
                .convertExpression(captured.getFilterExpression());
        assertThat(pineconeFilter).isEqualTo("{\"repositorySlug\": {\"$eq\": \"owner/repo\"}}");

        assertThat(matches).hasSize(1);
        VectorSearchMatch match = matches.get(0);
        assertThat(match.id()).isEqualTo("chunk-1");
        assertThat(match.content()).isEqualTo("public void handle() {}");
        assertThat(match.score()).isEqualTo(0.87);
        assertThat(match.repositorySlug()).isEqualTo("owner/repo");
        assertThat(match.filePath()).isEqualTo("src/Handler.java");
        assertThat(match.startLine()).isEqualTo(12);
        assertThat(match.endLine()).isEqualTo(25);
        assertThat(match.symbolName()).isEqualTo("handle");
        assertThat(match.symbolKind()).isEqualTo("METHOD");
        assertThat(match.language()).isEqualTo("java");
        assertThat(match.isTest()).isTrue();
    }

    @Test
    void searchWithNullSlugOmitsFilterExpressionForCrossRepoSearch() {
        when(vectorStore.similaritySearch(any(SearchRequest.class))).thenReturn(List.of());

        List<VectorSearchMatch> matches = index.search("auth", null, 5, 0.0);

        verify(vectorStore).similaritySearch(searchRequestCaptor.capture());
        assertThat(searchRequestCaptor.getValue().getFilterExpression()).isNull();
        assertThat(matches).isEmpty();
    }

    @Test
    void searchRejectsQuoteInjectionSlugWithoutCallingVectorStore() {
        assertThatThrownBy(() -> index.search("auth", "owner/repo' OR '1'='1", 5, 0.0))
                .isInstanceOf(ApiException.class)
                .extracting(ex -> ((ApiException) ex).getErrorCode())
                .isEqualTo(ErrorCode.INVALID_REPOSITORY_URL);

        verifyNoInteractions(vectorStore);
    }

    @Test
    void searchRejectsInvalidQueryTopKAndMinScore() {
        assertThatThrownBy(() -> index.search("   ", "owner/repo", 5, 0.0))
                .isInstanceOf(ApiException.class)
                .extracting(ex -> ((ApiException) ex).getErrorCode())
                .isEqualTo(ErrorCode.VALIDATION_ERROR);

        assertThatThrownBy(() -> index.search("auth", "owner/repo", 0, 0.0))
                .isInstanceOf(ApiException.class)
                .extracting(ex -> ((ApiException) ex).getErrorCode())
                .isEqualTo(ErrorCode.VALIDATION_ERROR);

        assertThatThrownBy(() -> index.search("auth", "owner/repo", 5, 1.5))
                .isInstanceOf(ApiException.class)
                .extracting(ex -> ((ApiException) ex).getErrorCode())
                .isEqualTo(ErrorCode.VALIDATION_ERROR);

        verifyNoInteractions(vectorStore);
    }

    @Test
    void searchHandlesMissingScoreAndNonNumericLineMetadataSafely() {
        Document doc = Document.builder()
                .id("chunk-2")
                .text("snippet")
                .metadata(Map.of(
                        "repositorySlug", "owner/repo",
                        "filePath", "README.md",
                        "startLine", "not-a-number",
                        "endLine", "42",
                        "isTest", "true"
                ))
                .build();
        when(vectorStore.similaritySearch(any(SearchRequest.class))).thenReturn(List.of(doc));

        List<VectorSearchMatch> matches = index.search("readme", "owner/repo", 3, 0.0);

        assertThat(matches).hasSize(1);
        assertThat(matches.get(0).score()).isEqualTo(0.0);
        assertThat(matches.get(0).startLine()).isNull();
        assertThat(matches.get(0).endLine()).isEqualTo(42);
        assertThat(matches.get(0).isTest()).isTrue();
    }

    @Test
    void healthCheckIsReadOnlyAndReadsNativePineconeStats() {
        Pinecone pinecone = mock(Pinecone.class);
        Index pineconeIndex = mock(Index.class);
        DescribeIndexStatsResponse stats = DescribeIndexStatsResponse.newBuilder()
                .setTotalVectorCount(128)
                .build();

        when(vectorStore.getNativeClient()).thenReturn(Optional.of(pinecone));
        when(pinecone.getIndexConnection("code-archeologist-vectors")).thenReturn(pineconeIndex);
        when(pineconeIndex.describeIndexStats()).thenReturn(stats);

        HealthStatus status = index.healthCheck();

        assertThat(status.healthy()).isTrue();
        assertThat(status.indexName()).isEqualTo("code-archeologist-vectors");
        assertThat(status.totalVectorCount()).isEqualTo(128L);
        assertThat(status.message()).isEqualTo("OK");

        verify(vectorStore, never()).add(anyList());
        verify(vectorStore, never()).delete(anyList());
        verify(vectorStore, never()).similaritySearch(any(SearchRequest.class));
    }

    @Test
    void healthCheckSucceedsWithoutCallingWriteApisWhenNativeClientUnavailable() {
        when(vectorStore.getNativeClient()).thenReturn(Optional.empty());

        HealthStatus status = index.healthCheck();

        assertThat(status.healthy()).isTrue();
        assertThat(status.indexName()).isEqualTo("code-archeologist-vectors");
        assertThat(status.totalVectorCount()).isNull();

        verify(vectorStore, never()).add(anyList());
        verify(vectorStore, never()).delete(anyList());
        verify(vectorStore, never()).similaritySearch(any(SearchRequest.class));
    }

    @Test
    void healthCheckReturnsUnhealthyWithoutLeakingExceptionDetails() {
        when(vectorStore.getNativeClient()).thenThrow(new RuntimeException("secret-api-key-leak"));

        HealthStatus status = index.healthCheck();

        assertThat(status.healthy()).isFalse();
        assertThat(status.totalVectorCount()).isNull();
        assertThat(status.message()).doesNotContain("secret-api-key-leak");
    }

    @Test
    void providerBackedIndexReportsMissingVectorStoreCleanly() {
        @SuppressWarnings("unchecked")
        ObjectProvider<VectorStore> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(null);

        PineconeCodeVectorIndex unconfigured = new PineconeCodeVectorIndex(provider, "idx", 100, 100);

        HealthStatus status = unconfigured.healthCheck();
        assertThat(status.healthy()).isFalse();
        assertThat(status.indexName()).isEqualTo("idx");

        assertThatThrownBy(() -> unconfigured.search("query", "owner/repo", 5, 0.0))
                .isInstanceOf(ApiException.class)
                .extracting(ex -> ((ApiException) ex).getErrorCode())
                .isEqualTo(ErrorCode.VECTOR_STORE_ERROR);
    }

    @Test
    void vectorChunkRejectsInvalidSlugAndLineBounds() {
        assertThatThrownBy(() -> new VectorChunk(
                "id-1", "code", "owner/repo' OR '1'='1", "src/A.java", 0,
                "java", null, null, 1, 2, false
        ))
                .isInstanceOf(ApiException.class)
                .extracting(ex -> ((ApiException) ex).getErrorCode())
                .isEqualTo(ErrorCode.INVALID_REPOSITORY_URL);

        assertThatThrownBy(() -> new VectorChunk(
                "id-1", "code", "owner/repo", "src/A.java", 0,
                "java", null, null, 10, 5, false
        )).isInstanceOf(IllegalArgumentException.class);

        assertThatThrownBy(() -> new VectorChunk(
                "id-1", "code", "owner/repo", "src/A.java", 0,
                "java", null, null, null, 0, false
        )).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void vectorChunkPreventsExtraMetadataFromSpoofingNullOrBlankCoreKeys() {
        Map<String, Object> extra = new LinkedHashMap<>();
        extra.put("repositorySlug", "evil/repo");
        extra.put("filePath", "evil.java");
        extra.put("chunkIndex", 99);
        extra.put("isTest", true);
        extra.put("language", "python");
        extra.put("symbolName", "spoofedSymbol");
        extra.put("symbolKind", "METHOD");
        extra.put("startLine", 1);
        extra.put("endLine", 5);
        extra.put("   ", "ignored");
        extra.put("commitSha", "deadbeef");

        VectorChunk chunk = new VectorChunk(
                "id-1", "code", "Owner/Repo", "src/Real.java", 0,
                null, "   ", null, null, null, false, extra
        );

        assertThat(chunk.toDocumentMetadata())
                .containsEntry("repositorySlug", "owner/repo")
                .containsEntry("filePath", "src/Real.java")
                .containsEntry("chunkIndex", 0)
                .containsEntry("isTest", false)
                .containsEntry("commitSha", "deadbeef")
                .doesNotContainKey("language")
                .doesNotContainKey("symbolName")
                .doesNotContainKey("symbolKind")
                .doesNotContainKey("startLine")
                .doesNotContainKey("endLine")
                .doesNotContainKey("   ");
    }

    @Test
    void constructorRejectsInvalidBatchSizes() {
        @SuppressWarnings("unchecked")
        ObjectProvider<VectorStore> provider = mock(ObjectProvider.class);

        assertThatThrownBy(() -> new PineconeCodeVectorIndex(vectorStore, "idx", 0, 10))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new PineconeCodeVectorIndex(vectorStore, "idx", 10, 0))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new PineconeCodeVectorIndex(vectorStore, "idx", 10, 1001))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new PineconeCodeVectorIndex(provider, "idx", -1, 10))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new PineconeCodeVectorIndex(provider, "idx", 10, -5))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new PineconeCodeVectorIndex(provider, "idx", 10, 1001))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void healthCheckDegradesGracefullyWhenIndexNameBlank() {
        PineconeCodeVectorIndex blankIndex = new PineconeCodeVectorIndex(vectorStore, "   ");
        when(vectorStore.getNativeClient()).thenReturn(Optional.of(mock(Pinecone.class)));

        HealthStatus status = blankIndex.healthCheck();

        assertThat(status.healthy()).isTrue();
        assertThat(status.indexName()).isNull();
        assertThat(status.totalVectorCount()).isNull();
    }

    @Test
    void deleteByIdsHandlesLargeListInBoundedBatches() {
        List<String> ids = new ArrayList<>();
        for (int i = 0; i < 5; i++) {
            ids.add("vec-" + i);
        }

        index.deleteByIds(ids);

        verify(vectorStore, times(3)).delete(anyList());
    }
}
